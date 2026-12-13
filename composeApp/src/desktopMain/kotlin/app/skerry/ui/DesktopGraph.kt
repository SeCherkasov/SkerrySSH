package app.skerry.ui

import app.skerry.ui.app.RenderBackend
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.io.PrivateConfig
import app.skerry.shared.vault.BouncyCastleSshKeyGenerator
import app.skerry.shared.vault.FileCredentialUsageLog
import app.skerry.shared.vault.FileSecurityLog
import app.skerry.shared.vault.SecurityEventType
import app.skerry.shared.vault.FileVault
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.TrashStore
import app.skerry.shared.vault.WorkspaceLayoutStore
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.snippet.VaultSnippetStore
import app.skerry.shared.sync.FileSyncStateStore
import app.skerry.shared.sync.KtorSyncClient
import app.skerry.shared.tunnel.VaultTunnelStore
import app.skerry.ui.sync.FileReconcileDebtStore
import app.skerry.ui.sync.FileSyncConfigStore
import app.skerry.shared.ai.AiSettingsStore
import app.skerry.shared.ai.local.IsolatedLlmRuntime
import app.skerry.shared.ai.local.ProcessLlmHostLauncher
import app.skerry.shared.ai.local.LocalModelStore
import app.skerry.shared.ai.local.ModelDownloader
import app.skerry.ui.ai.LocalAiDeps
import app.skerry.ui.ai.aiProviderFactory
import app.skerry.ui.ai.AiAssistantController
import app.skerry.ui.sync.SyncCoordinator
import app.skerry.ui.host.HostManagerController
import app.skerry.ui.i18n.UiLanguage
import app.skerry.ui.identity.CredentialManagerController
import app.skerry.ui.snippet.SnippetManager
import app.skerry.ui.terminal.DEFAULT_TERMINAL_FONT_SIZE
import app.skerry.ui.terminal.DEFAULT_TERMINAL_LETTER_SPACING
import app.skerry.ui.terminal.DEFAULT_TERMINAL_LINE_HEIGHT
import app.skerry.ui.terminal.DEFAULT_TERMINAL_SCROLLBACK
import app.skerry.ui.terminal.TerminalCursorStyle
import app.skerry.ui.terminal.TerminalFont
import app.skerry.ui.tunnel.TunnelManager
import app.skerry.ui.tunnel.resolveTunnelHost
import app.skerry.ui.vault.AutoLockDuration
import app.skerry.ui.vault.ResetScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

internal class DesktopGraph private constructor(
    private val dir: Path,
    private val prefs: FilePrefs,
    private val shutdown: DesktopShutdown,
) : AutoCloseable {
    private fun ownedScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also {
        shutdown.own { runBlocking { it.coroutineContext[Job]?.cancelAndJoin() } }
    }
    private val trustScope = ownedScope()
    // Local encrypted vault is created FIRST: the whole workspace (hosts/groups/snippets/tunnels/
    // known-hosts) lives in its records and E2E-syncs. The master-password gate (App -> VaultGate)
    // blocks the whole UI, so by the time anything connects to or reads it the vault is unlocked.
    val vault = FileVault(
        dir.resolve("vault.json").toString().toPath(),
        IonspinVaultCrypto(),
        deviceId(dir),
        FileSystem.SYSTEM,
        now = { Instant.now().toString() },
        // The main secrets file itself is 0600, not just the directory (unlike security_events.json
        // below): protection should not be single-layered in case of a permission-preserving copy/backup.
        harden = { PrivateConfig.harden(Path.of(it.toString())) },
    )
    // Local (non-synced) security event log: master password change, biometrics, unlock. Written
    // by the controller behind the gate; read by Settings -> Security.
    val securityLog = FileSecurityLog(
        dir.resolve("security_events.json").toString().toPath(),
        FileSystem.SYSTEM,
        harden = { PrivateConfig.harden(Path.of(it.toString())) },
    ) { Instant.now().toString() }
    init { shutdown.own(vault::lock) }
    val trustedDevice = buildTrustedDevice(dir, prefs, vault, securityLog, trustScope)
    val biometrics = trustedDevice?.biometrics
    private val connections = DesktopConnections(dir, prefs, vault, securityLog, ownedScope())
    init { shutdown.own { runBlocking { connections.jumpHosts.closeIdle() } } }
    // Host manager: profiles are HOST records in the vault, tree order lives in the layout record
    // ([VaultHostStore]/[WorkspaceLayout]). The vault starts locked (empty list); the controller
    // reloads via reload() after unlock. id is a random UUID.
    // Trash for the personal vault: deletions made through these stores keep a restorable snapshot
    // (Settings -> Trash). Passed explicitly — the stores default to deleting outright so a team
    // vault never grows a trash of its own.
    val trash = TrashStore(vault)
    val hostStore = VaultHostStore(vault, trash = trash)
    val hosts = HostManagerController(hostStore) { UUID.randomUUID().toString() }
    // Workspace layout in the vault: empty folders (and tree order) sync as a single record. Read
    // after unlock (vault starts locked) and written on change.
    val workspaceLayout = WorkspaceLayoutStore(vault)
    // Flat vault model: keychain secrets are CREDENTIAL records; a host references a secret
    // directly via credentialId.
    // Local (non-synced) usage trail behind the Vault panel's dates: when a secret was added, when it
    // last authenticated, how often it was copied. Ids and timestamps only — hardened like the
    // security log, since it is audit metadata about this device.
    val credentialUsage = FileCredentialUsageLog(
        dir.resolve("credential_usage.json").toString().toPath(),
        FileSystem.SYSTEM,
        harden = { PrivateConfig.harden(Path.of(it.toString())) },
    ) { Instant.now().toString() }
    val credentials = CredentialManagerController(CredentialStore(vault, trash), credentialUsage) { UUID.randomUUID().toString() }
    // Self-hosted sync: coordinator ties together the network client (Ktor+SRP), crypto, and the
    // local vault. The server binding persists to sync.json (0600): non-secret data
    // (URL/accountId/deviceId) plus an optional refresh token sealed under dataKey (keep-connected).
    // deviceId is the stable one reused elsewhere. The sync cursor is in-memory for now (re-pull on
    // start; LWW is idempotent). Reloading list managers after sync/unlock is deferred via a var:
    // tunnels/snippets are created below, and sync references reload through this var (called only
    // after full initialization).
    private val tunnelScope = ownedScope()
    var reloadManagers: suspend (Set<app.skerry.shared.vault.RecordType>) -> Unit = {}
    // The teams coordinator is created below (it needs the sync session), but onSynced must call
    // it: the team key arrives as a TEAM record via the regular account sync. Wired late via a var.
    var teamsForSync: app.skerry.ui.teams.TeamsCoordinator? = null
    val sync = SyncCoordinator(
        clientFactory = { url -> KtorSyncClient(url) },
        crypto = IonspinVaultCrypto(),
        vault = vault,
        configStore = FileSyncConfigStore(dir.resolve("sync.json")),
        // Reactivation rebuilds this device still owes — beside the link, not on it: a disconnect or a
        // connect to another server must not take a debt the reconcile never paid (issue #170).
        debtStore = FileReconcileDebtStore(dir.resolve("sync-reconcile")),
        // Persistent delta-sync cursor: survives restarts, otherwise every start would be a full re-pull since 0.
        syncState = FileSyncStateStore(dir.resolve("sync-cursor.json")),
        deviceIdProvider = { deviceId(dir) },
        deviceName = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Skerry desktop",
        // Sync pulled records directly into the vault; refresh managers or the data stays invisible until re-entry.
        onSynced = { types ->
            reloadManagers(types)
            if (app.skerry.shared.vault.RecordType.TEAM in types) teamsForSync?.onAccountSynced()
        },
        onRecordsRejected = { count -> securityLog.record(SecurityEventType.SyncRecordsRejected, count.toString()) },
        // A trusted device opens the vault with nobody's password; the pairing code carries the account key.
        pairingNeedsPassword = { biometrics?.isEnabled() == true },
        // A trust sealed the replaced key; FileVault refuses it now, and the user would be back to
        // typing the password. See TrustedDeviceUpkeep.
        onDataKeyAdopted = {
            trustedDevice?.upkeep?.resealAfterKeyAdoption()
            false
        },
    )
    init { shutdown.stopFirst(sync::close) }
    // Teams (zero-knowledge record sharing between accounts): coordinator layered on the same sync
    // session. Per-team vaults live in config/teams/ (dataKey = teamKey from the account vault's
    // TEAM record); team-sync cursors are in their own file. Team WS signals arrive via onTeamSignal.
    val teams = app.skerry.ui.teams.TeamsCoordinator(
        scope = ownedScope(),
        live = { sync.currentTeamLink() },
        vault = vault,
        crypto = IonspinVaultCrypto(),
        teamVaults = app.skerry.shared.team.TeamVaults(
            dir = dir.resolve("teams").toString().toPath(),
            crypto = IonspinVaultCrypto(),
            deviceId = deviceId(dir),
            fileSystem = FileSystem.SYSTEM,
            harden = { PrivateConfig.harden(Path.of(it.toString())) },
            now = { Instant.now().toString() },
        ),
        teamState = FileSyncStateStore(dir.resolve("team-cursor.json")),
        newId = { UUID.randomUUID().toString() },
        onTeamsChanged = {
            tunnelScope.launch {
                reloadManagers(app.skerry.shared.vault.RecordType.entries.toSet())
            }
        },
    )
    init { shutdown.own(teams::lock); teamsForSync = teams }
    // A missing team key (skipped by an older client's delta sync) is only fixed by a full re-pull.
    init { teams.onKeyMissing = { sync.recoverFullPull() } }
    init { sync.onTeamSignal = teams::onSignal }
    // SSH key generation in the Vault section: BouncyCastle over the sshj format (the same one the transport reads).
    val keyGenerator = BouncyCastleSshKeyGenerator()
    // Parses imported SSH certificates (Vault -> Certificates section) via sshj over the ssh-wire format.
    // Global tunnels: saved forwards in tunnels.json. Its own transport, not [DesktopConnections.probeTransport]: a
    // tunnel opens with no terminal and no prompt, so an unknown host is refused rather than accepted
    // — this connection must not be the one that settles a host's identity. CA-aware for the same
    // reason the real transport is: a host claimed by a trusted CA has to present a valid certificate
    // here too, or the CA is trusted everywhere except where nobody is looking. Host/secret resolution
    // goes through the graph (hosts + credentials in the unlocked vault). Scope lives for the app's
    // lifetime.
    val tunnels = TunnelManager(
        store = VaultTunnelStore(vault, trash),
        transport = connections.tunnelTransport,
        // useForConnect, not find: a tunnel authenticates with the secret every time it comes up,
        // which is exactly what "last used" in the Vault panel reports.
        resolve = { hostId -> resolveTunnelHost(hostId, findHost = hosts::find, findCredential = credentials::useForConnect) },
        scope = tunnelScope,
        scanTransport = connections.probeTransport,
    ) { UUID.randomUUID().toString() }
    init { shutdown.own(tunnels::closeAll) }
    // Saved snippets: the command library is SNIPPET records in the vault (commands may contain
    // inline credentials, so they share encryption and E2E sync). Run targets the active terminal.
    val snippets = SnippetManager(VaultSnippetStore(vault, trash)) { UUID.randomUUID().toString() }
    // Runbooks: RUNBOOK records in the same vault (steps carry the same kind of inline secrets as
    // snippets). The runner is app-scoped so a procedure survives switching tabs; its coroutine
    // scope is the app's, and the vault gate ends any run on lock (see tearDownForLock).
    val runbooks = app.skerry.ui.runbook.RunbookManager(
        app.skerry.shared.runbook.VaultRunbookStore(vault, trash),
    ) { UUID.randomUUID().toString() }
    // History of past runs: RUNBOOK_RUN records next to the runbooks themselves, capped per
    // runbook. It holds outcomes and timings only — never a command line or its output.
    val runbookHistory = app.skerry.shared.runbook.VaultRunbookRunStore(vault)
    val runbookRunner = app.skerry.ui.runbook.RunbookRunner(
        scope = tunnelScope,
        newId = { UUID.randomUUID().toString() },
        onFinished = runbookHistory::record,
    )
    init { shutdown.own(runbookRunner::close) }
    // AI assistant: settings (provider/BYOK/local model) are an encrypted SETTINGS record in the
    // vault; a request routes to the cloud or to the local runtime (Llamatik/llama.cpp). Local AI:
    // GGUF models under ~/.local/share/skerry/models (XDG), downloaded with resume and sha256
    // verification. The vault starts locked (settings default); the controller reloads settings after unlock.
    val aiSettingsStore = AiSettingsStore(vault)
    val localModelStore = LocalModelStore(FileSystem.SYSTEM, dataDir().resolve("models").toString().toPath())
    private val inferenceRuntime = IsolatedLlmRuntime(ProcessLlmHostLauncher(contextLength = 4096))
    init { shutdown.own { runBlocking { inferenceRuntime.close() } } }
    val localAi = LocalAiDeps(
        store = localModelStore,
        downloader = ModelDownloader(FileSystem.SYSTEM, localModelStore),
        // Inference runs in a child JVM: llama.cpp aborts the process on some inputs and corrupts
        // memory when loaded next to Skia/AWT (issue #37). Out of process, a native crash costs one
        // answer instead of every open SSH session.
        runtime = inferenceRuntime,
    )
    private val aiScope = ownedScope()
    val ai = AiAssistantController(
        initialSettings = aiSettingsStore.load(),
        persist = aiSettingsStore::save,
        providerFactory = aiProviderFactory(localAi),
        scope = aiScope,
        reload = aiSettingsStore::load,
        localInstalled = localAi::installed,
        models = localAi.modelsController(aiScope),
    )
    // Update notice: the "check for updates" toggle is a synced SETTINGS record in the vault; the
    // daily GitHub Releases check starts only after unlock (updates.refresh() in reloadManagers).
    val updates = app.skerry.ui.update.updateNoticeController(vault, tunnelScope)
    // Secret migration into the vault (IDENTITY -> CREDENTIAL, host -> direct credentialId) on
    // unlock is idempotent. Afterward, managers are reloaded and the sync session is silently
    // restored. There is no more migration of the old local workspace (hosts/snippets/tunnels.json):
    // the workspace lives in vault records.
    // All managers now exist, so reload is wired up (used both from onSynced and on unlock).
    val catalogReload = app.skerry.ui.vault.VaultCatalogs(
        hosts, snippets, runbooks, tunnels, connections.knownHosts, credentials,
    ).reloader(vault, ai, updates)
    init { reloadManagers = { types -> catalogReload.reload(types) } }
    val onVaultUnlocked: suspend () -> Unit = {
        if (catalogReload.reload()) {
            tunnels.startAutostart()
            kotlinx.coroutines.withContext(Dispatchers.Default) { trash.purgeExpired() }
            sync.resumeAfterUnlock()
        }
    }
    // Vault reset (forgotten password / corrupted file). Hosts/snippets/tunnels are vault records,
    // so Vault.reset() already erased them along with the secrets (zero-knowledge: they can't be
    // recovered without the master password — "keep profiles, wipe only secrets" is technically
    // impossible). This only cleans data OUTSIDE the vault and reflects the emptied vault in the
    // managers. The vault is locked at this point.
    val onVaultReset: (ResetScope) -> Unit = { resetScope ->
        tunnels.closeAll()
        // Team keys lived in the erased vault, so local team vaults can no longer be opened; lock them.
        teams.lock()
        // The security log refers to the erased vault (password change/biometrics/pairing); on any
        // reset it becomes stale and could leak device names, so it's always cleared.
        securityLog.clear()
        // Same for the usage trail: its ids point at secrets that no longer exist, and a new vault
        // must not inherit dates from the erased one.
        credentialUsage.clear()
        // The reset erased the dataKey, so the sealed sync refresh token is wrapped under a dead key.
        // Disconnects from the server, otherwise settings would show "Linked" with no way to log in.
        // (The trusted device, if any, was dropped by the gate's reset.) Clean start: create a new
        // vault and reconnect sync.
        sync.disconnect()
        // Hosts/groups are erased along with the vault on any reset, so their local UI traces
        // (recents, collapse state, empty folders) are cleared too: otherwise group names and host
        // UUIDs that no longer exist would remain visible.
        prefs.setLines("recent_connections", emptyList())
        prefs.setLines("collapsed_groups", emptyList())
        prefs.setLines("custom_groups", emptyList())
        // Factory reset: also wipes trusted keys (non-vault) and terminal settings.
        if (resetScope == ResetScope.Everything) resetPreferences()
        hosts.reload()
        snippets.reload()
        runbooks.reload()
        tunnels.reload()
        // The vault is locked after reset, so this clears the in-memory secret list (all() is empty
        // on a locked vault); the list rereads when a new vault is created and unlocked.
        credentials.reload()
    }
    // Session sharing (relay on the sync server): the host side and the directory of what the
    // account's teams are sharing right now. Both ride the same sync session and team keys.
    val sessionShare = app.skerry.ui.share.SessionShareController(
        liveLink = { sync.currentShareLink() },
        teamKey = { teamId -> teams.teamKey(teamId) },
        crypto = IonspinVaultCrypto(),
        newShareId = { UUID.randomUUID().toString().lowercase() },
        scope = ownedScope(),
    )
    init { shutdown.own(sessionShare::stop) }
    val sharedSessions = app.skerry.ui.share.SharedSessionsController(
        liveLink = { sync.currentShareLink() },
        teams = { teams.teams.value.filter { it.hasKey }.map { t -> t.id to t.name } },
        teamKey = { teamId -> teams.teamKey(teamId) },
        crypto = IonspinVaultCrypto(),
        scope = ownedScope(),
    )
    // A share started or ended somewhere in the team: re-read the directory rather than wait for
    // the user to reopen the screen.
    init { teams.onSharesChanged = { sharedSessions.refresh() } }
    val deps = AppDependencies(
        transport = connections.transport,
        jumpHosts = connections.jumpHosts,
        hosts = hosts,
        vault = vault,
        credentials = credentials,
        knownHosts = connections.knownHosts,
        trustedCas = connections.trustedCas,
        keyGenerator = keyGenerator,
        securityKeyService = connections.securityKeys,
        agentPrompts = connections.agentPrompts,
        securityKeyPrompts = connections.securityKeyPrompts,
        certificateInspector = connections.certificateInspector,
        secretFiles = connections.secretFiles,
        biometrics = biometrics,
        tunnels = tunnels,
        snippets = snippets,
        runbooks = runbooks,
        runbookRunner = runbookRunner,
        runbookHistory = runbookHistory,
        sync = sync,
        teams = teams,
        sessionShare = sessionShare,
        sharedSessions = sharedSessions,
        localAi = localAi,
        audioOutputs = app.skerry.shared.audio.JavaSoundOutputs(),
    )
    val keyboardInteractive get() = connections.keyboardInteractive
    val hostTrust get() = connections.hostTrust
    val probeTransport get() = connections.probeTransport
    val vncTransport = app.skerry.shared.vnc.VncTcpTransport()
    val rdpTransport = app.skerry.shared.rdp.RdpTcpTransport(
            // Trust on first use, hardened to 0600 like known_hosts: an RDP host signs its own
            // certificate unless an enterprise CA issued one, so the platform trust store would
            // refuse nearly every server.
            app.skerry.shared.rdp.FileRdpCertificateStore(
                dir.resolve("rdp_known_certs").toString().toPath(),
                FileSystem.SYSTEM,
                harden = { PrivateConfig.harden(Path.of(it.toString())) },
                trust = connections.hostTrustDecider,
            ),
            // Playback for a profile that asks for the session's sound (MS-RDPEA).
            audioPlayers = app.skerry.shared.audio.JavaSoundPlayers(),
            // H.264 in the graphics pipeline, on a machine that has an ffmpeg to decode it with.
            // Pinning the app to software rendering pins the decode too (F-29/F-30).
            h264Decoders = app.skerry.shared.rdp.egfx.FfmpegH264Decoders(
                hardwareDecode = prefs.id("render_backend", RenderBackend.DEFAULT, RenderBackend::fromId) !=
                    RenderBackend.SOFTWARE,
            ),
            // Desktop memory affords the spec's full EGFX cache; the small cache costs retransmission (F-07).
            egfxSmallCache = false,
        )

    private fun resetPreferences() {
        connections.knownHosts.mismatches.toList().forEach { connections.knownHosts.reject(it) }
        connections.knownHosts.entries.toList().forEach { connections.knownHosts.forget(it) }
        prefs.set("terminal_font", TerminalFont.DEFAULT.id)
        prefs.set("terminal_font_size", DEFAULT_TERMINAL_FONT_SIZE)
        prefs.set("terminal_line_height", DEFAULT_TERMINAL_LINE_HEIGHT.toString())
        prefs.set("terminal_letter_spacing", DEFAULT_TERMINAL_LETTER_SPACING.toString())
        prefs.set("ui_language", UiLanguage.DEFAULT.id)
        prefs.set("terminal_scrollback", DEFAULT_TERMINAL_SCROLLBACK)
        prefs.set("terminal_cursor_style", TerminalCursorStyle.DEFAULT.id)
        prefs.set("terminal_show_title", false)
        prefs.set("terminal_clipboard_write", false)
        prefs.set("terminal_prod_warnings", false)
        prefs.set("terminal_highlight_input", true)
        prefs.set("terminal_highlight_output", false)
        prefs.set("auto_lock", AutoLockDuration.DEFAULT.id)
        prefs.set("lock_on_background", true)
    }

    override fun close() = shutdown.close()

    companion object {
        fun create(dir: Path, prefs: FilePrefs): DesktopGraph {
            val shutdown = DesktopShutdown()
            return runCatching { DesktopGraph(dir, prefs, shutdown) }.getOrElse { failure ->
                runCatching { shutdown.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }
}
