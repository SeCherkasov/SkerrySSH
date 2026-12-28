package app.skerry.android

import app.skerry.shared.ai.local.IsolatedLlmRuntime
import app.skerry.shared.ai.local.LocalModelStore
import app.skerry.shared.ai.local.ModelDownloader
import app.skerry.shared.ai.local.ServiceLlmHostLauncher
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.snippet.VaultSnippetStore
import app.skerry.shared.ssh.FileHostKeyMismatchStore
import app.skerry.shared.ssh.HostCertificateVerifier
import app.skerry.shared.ssh.KeyFileResolver
import app.skerry.shared.ssh.ReadOnlyHostKeyVerifier
import app.skerry.shared.ssh.RoutingTransport
import app.skerry.shared.ssh.SshjCaKeyParser
import app.skerry.shared.ssh.SshjTransport
import app.skerry.shared.ssh.TofuHostKeyVerifier
import app.skerry.shared.ssh.UnknownHost
import app.skerry.shared.ssh.VaultKnownHostsStore
import app.skerry.shared.ssh.VaultTrustedCaStore
import app.skerry.shared.sync.FileSyncStateStore
import app.skerry.shared.sync.KtorSyncClient
import app.skerry.shared.trust.asDecider
import app.skerry.shared.tunnel.VaultTunnelStore
import app.skerry.shared.vault.AndroidBiometricKeyStore
import app.skerry.shared.vault.BouncyCastleSshKeyGenerator
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.FileBioArtifactStore
import app.skerry.shared.vault.FileBiometricSupportStore
import app.skerry.shared.vault.FileCredentialUsageLog
import app.skerry.shared.vault.FileSecurityLog
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.OkioSecretFileReader
import app.skerry.shared.vault.SecurityEventType
import app.skerry.shared.vault.SshjCertificateInspector
import app.skerry.shared.vault.TrashStore
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultBiometrics
import app.skerry.ui.AppDependencies
import app.skerry.ui.ai.LocalAiDeps
import app.skerry.ui.connection.KeyboardInteractivePromptController
import app.skerry.ui.host.HostManagerController
import app.skerry.ui.identity.CredentialManagerController
import app.skerry.ui.known.KnownHostsController
import app.skerry.ui.known.TrustedCaController
import app.skerry.ui.share.SessionShareController
import app.skerry.ui.share.SharedSessionsController
import app.skerry.ui.snippet.SnippetManager
import app.skerry.ui.sync.SyncCoordinator
import app.skerry.ui.teams.TeamsCoordinator
import app.skerry.ui.trust.HostTrustPromptController
import app.skerry.ui.tunnel.TunnelManager
import app.skerry.ui.tunnel.resolveTunnelHost
import app.skerry.ui.vault.AndroidSecretFileReader
import app.skerry.ui.vault.ResetScope
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath

internal class AndroidAppGraph(
    val deps: AppDependencies,
    val keyboardInteractive: KeyboardInteractivePromptController,
    val hostTrust: HostTrustPromptController,
    val onVaultReset: (ResetScope) -> Unit,
    val onVaultUnlocked: suspend () -> Unit,
)

private val vaultHandoff = AndroidVaultHandoff()

internal suspend fun buildAndroidGraph(
    dir: File,
    platform: AndroidGraphPlatform,
    scope: CoroutineScope,
    settingsIo: AndroidSettingsIo,
    onSyncCreated: (SyncCoordinator) -> Unit,
): AndroidAppGraph {
    val crypto = IonspinVaultCrypto()
    val vault = vaultHandoff.replace {
        FileVault(dir.resolve("vault.json").absolutePath.toPath(), crypto, deviceId(dir), FileSystem.SYSTEM) {
            System.currentTimeMillis().toString()
        }
    }
    return AndroidGraphBuilder(dir, platform, scope, settingsIo, crypto, vault).build(onSyncCreated)
}

private class AndroidGraphBuilder(
    private val dir: File,
    private val platform: AndroidGraphPlatform,
    scope: CoroutineScope,
    private val settingsIo: AndroidSettingsIo,
    private val crypto: IonspinVaultCrypto,
    private val vault: Vault,
) {
    private class Sharing(val sessionShare: SessionShareController, val sharedSessions: SharedSessionsController)

    // Local (non-synced) security event log: master password changes, biometrics, unlocks. Written
    // by the controller behind the gate; read by the More → Security section. ISO instant clock so
    // securityMoment parses correctly.
    private val securityLog = FileSecurityLog(
        dir.resolve("security_events.json").absolutePath.toPath(),
        FileSystem.SYSTEM,
        // File(...).toPath() (API 26) instead of Path.of (needs API 34) — compatible with minSdk 26.
        harden = { app.skerry.shared.io.PrivateConfig.harden(java.io.File(it.toString()).toPath()) },
    ) { Instant.now().toString() }
    // Trash for the personal vault: deletions made through these stores keep a restorable
    // snapshot (More -> Trash). Passed explicitly — the stores default to deleting outright so a
    // team vault never grows a trash of its own.
    private val trash = TrashStore(vault)
    // Local (non-synced) usage trail the Vault sheet reports: added / last used / copies. Ids and
    // timestamps only, hardened like the security log above.
    private val credentialUsage = FileCredentialUsageLog(
        dir.resolve("credential_usage.json").absolutePath.toPath(),
        FileSystem.SYSTEM,
        harden = { app.skerry.shared.io.PrivateConfig.harden(java.io.File(it.toString()).toPath()) },
    ) { Instant.now().toString() }
    private val credentials = CredentialManagerController(CredentialStore(vault, trash), credentialUsage) { UUID.randomUUID().toString() }
    // SSH transport (sshj, shared JVM source set). TOFU: a host's first key is remembered in the
    // vault (RecordType.KNOWN_HOST, synced across devices); a key change is rejected and logged to
    // the local (non-synced) known_hosts_mismatches so the known-hosts manager can warn and let the
    // user accept or reject the new key.
    private val knownHostsStore = VaultKnownHostsStore(vault)
    private val mismatchStore = FileHostKeyMismatchStore(dir.resolve("known_hosts_mismatches").toPath())
    // Live session transport: routes by connection type (SSH/Telnet/Serial). SSH carries the
    // TOFU verifier/known-hosts; Telnet/Serial are stateless (serial unsupported on Android).
    // Keyboard-interactive challenges (2FA codes) reach the UI through this controller; shared by
    // every transport that authenticates, so a tunnel or container probe prompts like a session.
    private val agentPrompts = app.skerry.ui.connection.AgentSignaturePromptController()
    private val keyboardInteractive = KeyboardInteractivePromptController()
    private val securityKeyPrompts = app.skerry.ui.securitykey.SecurityKeyPromptController()
    private val securityKeys = platform.securityKeys
    // Desktop parity: an unrecorded or changed host key/certificate is put to the user from
    // inside the handshake, so the verifiers take the blocking view of the same controller.
    private val hostTrust = HostTrustPromptController()
    private val hostTrustDecider = hostTrust.asDecider()
    // File-backed credentials (key/certificate kept outside the vault) are read at connect time:
    // `content://` refs go through the Storage Access Framework, plain paths through okio. Shared
    // by every transport that authenticates, and carrying the inspector so an expired certificate
    // is refused here, with its date, rather than as "server rejected the credentials".
    private val certificateInspector = SshjCertificateInspector()
    private val secretFiles = AndroidSecretFileReader(
        platform.context,
        OkioSecretFileReader(FileSystem.SYSTEM, homeDir = null),
    )
    private val keyFileResolver = KeyFileResolver(files = secretFiles, inspector = certificateInspector)
    // Certificate authorities trusted to vouch for host keys (@cert-authority); see the desktop
    // graph for the wrapping rule.
    private val trustedCaStore = VaultTrustedCaStore(vault)
    private val securityKeysEnabled = enabledForVault(vault, platform.securityKeysEnabled)
    private val sshTransport = SshjTransport(
        HostCertificateVerifier(
            trustedCaStore,
            TofuHostKeyVerifier(
                knownHostsStore,
                mismatchStore,
                now = { Instant.now().toString() },
                trust = hostTrustDecider,
            ),
        ) { Instant.now().epochSecond },
        keyFiles = keyFileResolver,
        agentFactory = app.skerry.shared.ssh.vaultAgentFactory(vault, securityLog, agentPrompts::confirm),
        keyboardInteractiveResponder = keyboardInteractive.responder,
        securityKeys = securityKeys,
        securityKeyPrompt = securityKeyPrompts,
        securityKeysEnabled = securityKeysEnabled,
    )
    // One login per jump host for every session typed through its shell; the lock closes idle ones.
    private val jumpHosts = app.skerry.shared.ssh.SharedConnectionPool(sshTransport)
    private val transport = RoutingTransport(
        ssh = sshTransport,
        // Read per connect: the setting is this device's consent to a mode a synced profile can carry.
        jumpShell = app.skerry.shared.jumpshell.JumpShellTransport(jumpHosts, platform.jumpShellEnabled),
    )
    private val knownHosts = KnownHostsController(knownHostsStore, mismatchStore) { Instant.now().toString() }
    private val trustedCas = TrustedCaController(
        trustedCaStore,
        SshjCaKeyParser(),
        newId = { UUID.randomUUID().toString() },
        now = { Instant.now().toString() },
    )
    // Host profiles are HOST records in the vault; tree order lives in a layout record. The vault
    // is locked at startup (list is empty); the controller reloads on unlock via reload().
    private val hostStore = VaultHostStore(vault, trash = trash)
    private val hosts = HostManagerController(hostStore) { UUID.randomUUID().toString() }
    // Biometrics: key in AndroidKeyStore, prompt hosted by this Activity. Weak reference so the
    // store doesn't hold the Activity and returns null instead of a destroyed instance after recreate.
    private val biometrics = VaultBiometrics(
        vault = vault,
        keyStore = AndroidBiometricKeyStore(platform.context, platform.activity::get),
        artifacts = FileBioArtifactStore(dir.resolve("vault.bio").absolutePath.toPath(), FileSystem.SYSTEM),
        deviceId = deviceId(dir),
        // Verdict for devices whose keystore never authorizes an auth-bound key (#23): persisted so
        // the settings row explains itself instead of offering a setup that cannot work.
        support = FileBiometricSupportStore(
            dir.resolve("vault.bio.unsupported").absolutePath.toPath(),
            FileSystem.SYSTEM,
            deviceId(dir),
        ),
    )
    // Read-only verifier, so neither of the two transports below can establish trust in a host
    // key — only a real session (TOFU) does. They differ on a host with no entry, because the
    // difference is whether anyone is waiting for the answer: the connection form is driven by
    // the user and names a host that is usually not saved yet, while activating a tunnel opens a
    // forward with no terminal and no prompt and must not settle a host's identity on its own.
    private val probeTransport = readOnlyTransport(UnknownHost.Accept)
    private val tunnelTransport = readOnlyTransport(UnknownHost.Refuse)
    private val tunnels = buildTunnels(scope)
    // Saved command snippets: SNIPPET records in the vault (commands may contain inline
    // credentials, hence shared encryption and E2E sync). Run into the terminal.
    private val snippets = SnippetManager(VaultSnippetStore(vault, trash)) { UUID.randomUUID().toString() }
    // Runbooks: RUNBOOK records in the same vault. The runner is app-scoped so a procedure
    // survives leaving the terminal screen; the vault gate ends any run on lock.
    private val runbooks = app.skerry.ui.runbook.RunbookManager(
        app.skerry.shared.runbook.VaultRunbookStore(vault, trash),
    ) { UUID.randomUUID().toString() }
    // History of past runs: RUNBOOK_RUN records next to the runbooks themselves, capped per
    // runbook. Outcomes and timings only — never a command line or its output.
    private val runbookHistory = app.skerry.shared.runbook.VaultRunbookRunStore(vault)
    private val runbookRunner = app.skerry.ui.runbook.RunbookRunner(
        scope = scope,
        newId = { UUID.randomUUID().toString() },
        onFinished = runbookHistory::record,
    )
    // Self-hosted sync: coordinator ties together the network client (Ktor+SRP), crypto, and vault.
    // Server binding is persisted in sync.json (non-secret: URL/accountId/deviceId); tokens and
    // password are not stored (re-auth via master password). deviceId is stable across records.
    // Sync cursor persists in sync-cursor.json (incremental pull after restart).
    // The teams coordinator is created after sync (it needs the session), but onSynced must call
    // it: the team key arrives via a TEAM record over the regular account sync. Late binding via var.
    private val catalogReload = app.skerry.ui.vault.VaultCatalogs(
        hosts, snippets, runbooks, tunnels, knownHosts, credentials,
    ).reloader(vault)

    fun build(onSyncCreated: (SyncCoordinator) -> Unit): AndroidAppGraph {
        // Sync must exist first; a later account pull with team records refreshes the teams catalog.
        var teamsForSync: TeamsCoordinator? = null
        val sync = buildSync { teamsForSync?.onAccountSynced() }
        onSyncCreated(sync)
        val teams = buildTeams(sync)
        teamsForSync = teams
        val sharing = buildSharing(sync, teams)
        val deps = assemble(sync, teams, sharing, buildLocalAi())
        return AndroidAppGraph(
            deps,
            keyboardInteractive,
            hostTrust,
            onVaultReset = { onVaultReset(it, sync, teams) },
            onVaultUnlocked = { onVaultUnlocked(sync) },
        )
    }

    private fun readOnlyTransport(unknownHost: UnknownHost): SshjTransport = SshjTransport(
        HostCertificateVerifier(
            trustedCaStore,
            ReadOnlyHostKeyVerifier(knownHostsStore, unknownHost),
        ) { Instant.now().epochSecond },
        keyFiles = keyFileResolver,
        keyboardInteractiveResponder = keyboardInteractive.responder,
        securityKeys = securityKeys,
        securityKeyPrompt = securityKeyPrompts,
        securityKeysEnabled = securityKeysEnabled,
    )

    private fun buildTunnels(scope: CoroutineScope): TunnelManager {
        val findHost = hosts::find
        val findCredential = credentials::useForConnect
        return TunnelManager(
            store = VaultTunnelStore(vault, trash),
            transport = tunnelTransport,
            // useForConnect (desktop parity): a tunnel authenticates with the secret on every start.
            resolve = { hostId -> resolveTunnelHost(hostId, findHost = findHost, findCredential = findCredential) },
            scope = scope,
            scanTransport = probeTransport,
        ) { UUID.randomUUID().toString() }
    }

    private fun buildSync(onTeamRecordsSynced: suspend () -> Unit): SyncCoordinator {
        val configDir = dir
        val biometricState = biometrics
        val reload = catalogReload
        val log = securityLog
        return SyncCoordinator(
            clientFactory = { url -> KtorSyncClient(url) },
            crypto = crypto,
            vault = vault,
            configStore = AndroidSyncConfigStore(File(configDir, "sync.json")),
            // Reactivation rebuilds this device still owes — beside the link, not on it: a disconnect or a
            // connect to another server must not take a debt the reconcile never paid (issue #170).
            debtStore = AndroidReconcileDebtStore(File(configDir, "sync-reconcile")),
            // Persistent delta-sync cursor: survives restart, otherwise every start would be a full re-pull since 0.
            syncState = FileSyncStateStore(File(configDir, "sync-cursor.json").toPath()),
            deviceIdProvider = { deviceId(configDir) },
            deviceName = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Skerry Android",
            // On sign-in the account's dataKey changes; biometrics wrapped under the old key would
            // unlock to the wrong key (synced records would fail to decrypt). Disable it here; the user
            // re-enables it under the new key. Return whether biometrics was enabled, so the coordinator
            // can prompt the UI to re-register it.
            onDataKeyAdopted = {
                val wasEnabled = biometricState.isEnabled()
                biometricState.disable()
                wasEnabled
            },
            // Sync pulled records directly into the vault; reload managers on the main thread so
            // synced data appears without requiring a re-visit.
            onSynced = { types ->
                reload.reload(types)
                if (app.skerry.shared.vault.RecordType.TEAM in types) onTeamRecordsSynced()
            },
            onRecordsRejected = { count -> log.record(SecurityEventType.SyncRecordsRejected, count.toString()) },
        )
    }

    // Teams (zero-knowledge record sharing between accounts): coordinator on top of the same sync
    // session, per-team vaults in filesDir/teams (dataKey = teamKey from the account vault's TEAM
    // record), team-sync cursors in their own file.
    private fun buildTeams(sync: SyncCoordinator): TeamsCoordinator {
        val reload = catalogReload
        val lifecycleScope = platform.lifecycleScope
        return TeamsCoordinator(
            live = { sync.currentTeamLink() },
            vault = vault,
            crypto = crypto,
            teamVaults = app.skerry.shared.team.TeamVaults(
                dir = dir.resolve("teams").absolutePath.toPath(),
                crypto = IonspinVaultCrypto(),
                deviceId = deviceId(dir),
                fileSystem = FileSystem.SYSTEM,
                // File(...).toPath() (API 26) instead of Path.of (API 34) — compatible with minSdk 26.
                harden = { app.skerry.shared.io.PrivateConfig.harden(java.io.File(it.toString()).toPath()) },
                now = { Instant.now().toString() },
            ),
            teamState = FileSyncStateStore(File(dir, "team-cursor.json").toPath()),
            newId = { UUID.randomUUID().toString() },
            onTeamsChanged = {
                lifecycleScope.launch(Dispatchers.Main) {
                    reload.reload()
                }
            },
        )
    }

    private fun buildSharing(sync: SyncCoordinator, teams: TeamsCoordinator): Sharing {
        // Session sharing (relay on the sync server): the host side and the directory of the teams'
        // live sessions. Desktop parity — same controllers over the same sync session and team keys.
        val sessionShare = SessionShareController(
            liveLink = { sync.currentShareLink() },
            teamKey = { teamId -> teams.teamKey(teamId) },
            crypto = IonspinVaultCrypto(),
            newShareId = { UUID.randomUUID().toString().lowercase() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        val sharedSessions = SharedSessionsController(
            liveLink = { sync.currentShareLink() },
            teams = { teams.teams.value.filter { it.hasKey }.map { t -> t.id to t.name } },
            teamKey = { teamId -> teams.teamKey(teamId) },
            crypto = IonspinVaultCrypto(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        teams.onSharesChanged = { sharedSessions.refresh() }
        // A missing team key (dropped by an older client's delta sync) is only fixed by a full re-pull.
        teams.onKeyMissing = { sync.recoverFullPull() }
        sync.onTeamSignal = teams::onSignal
        return Sharing(sessionShare, sharedSessions)
    }

    // Manager reload and sync resume on unlock (the coordinator manages its own scope): the live
    // sync paused by the lock comes back, a cold start restores the keep-connected session instead.
    private suspend fun onVaultUnlocked(sync: SyncCoordinator) {
        if (catalogReload.reload()) {
            tunnels.startAutostart()
            withContext(Dispatchers.Default) { trash.purgeExpired() }
            sync.resumeAfterUnlock()
        }
    }

    // Clears data outside the vault on reset. The vault file is already wiped and locked, so
    // Host profiles, snippets and tunnels are vault records. Reload the now-empty catalogs
    // after cleaning up the state outside the vault.
    private fun onVaultReset(resetScope: ResetScope, sync: SyncCoordinator, teams: TeamsCoordinator) {
        tunnels.closeAll()
        // The process-scoped keep-alive sessions carry credentials of the wiped vault: tear
        // them down. The graph itself stays — it reads the current dependency slice per call,
        // so it is not bound to the wiped instance.
        KeepAliveRuntime.sessions?.disconnectAll()
        // Team keys lived in the wiped vault; team vaults can no longer be opened, so lock their in-memory trace.
        teams.lock()
        // Reset wiped the dataKey, so the biometric artifact (`vault.bio`) and the sealed sync
        // refresh token are wrapped under a dead key. Disable biometrics and disconnect sync so the
        // fingerprint doesn't point at a nonexistent key and settings don't show "Linked" with no
        // way to sign in.
        biometrics.disable()
        sync.disconnect()
        // The security event log belongs to the wiped vault; always clear it on reset.
        securityLog.clear()
        // The usage trail names secrets the reset erased — it goes with them.
        credentialUsage.clear()
        // Hosts/groups are wiped with the vault on any reset; clear their local UI trace
        // (collapsed state) too, or stale group names would remain visible.
        settingsIo.writeCollapsedGroups(dir, emptySet())
        // Factory reset: additionally clears trusted keys (non-vault) and terminal settings.
        if (resetScope == ResetScope.Everything) resetTrustAndSettings()
        hosts.reload()
        snippets.reload()
        runbooks.reload()
        tunnels.reload()
        // The vault is locked after reset, so this clears the in-memory secret list (all() is
        // empty on a locked vault) — desktop parity; rereads on the next vault create + unlock.
        credentials.reload()
    }

    private fun resetTrustAndSettings() {
        knownHosts.mismatches.toList().forEach { knownHosts.reject(it) }
        knownHosts.entries.toList().forEach { knownHosts.forget(it) }
        settingsIo.resetAfterFactoryWipe(dir)
    }

    private fun buildLocalAi(): LocalAiDeps {
        // Local AI: GGUF models in the private filesDir/models (allowBackup=false so gigabyte-sized
        // weights don't break cloud backup); inference via Llamatik/llama.cpp arm64 in the ":llm"
        // process (LlmHostService) so a native abort doesn't take the app down. ctx 2048 keeps the
        // KV cache within a few hundred MiB on phone-class RAM.
        val localModelStore = LocalModelStore(FileSystem.SYSTEM, dir.resolve("models").absolutePath.toPath())
        return LocalAiDeps(
            store = localModelStore,
            downloader = ModelDownloader(FileSystem.SYSTEM, localModelStore),
            runtime = IsolatedLlmRuntime(ServiceLlmHostLauncher(platform.context, contextLength = 2048)),
        )
    }

    private fun buildRdpTransport(): app.skerry.shared.rdp.RdpTcpTransport = app.skerry.shared.rdp.RdpTcpTransport(
        app.skerry.shared.rdp.FileRdpCertificateStore(
            // The app's private files directory is already 0700 to other UIDs, so the
            // store needs no extra hardening here (unlike the desktop's config directory).
            dir.resolve("rdp_known_certs").absolutePath.toPath(),
            trust = hostTrustDecider,
        ),
        // Playback for a profile that asks for the session's sound (MS-RDPEA).
        audioPlayers = app.skerry.shared.audio.AndroidAudioPlayers(platform.context),
        // H.264 in the graphics pipeline, through the platform decoder.
        h264Decoders = app.skerry.shared.rdp.egfx.MediaCodecH264Decoders(),
    )

    private fun assemble(
        sync: SyncCoordinator,
        teams: TeamsCoordinator,
        sharing: Sharing,
        localAi: LocalAiDeps,
    ): AppDependencies = AppDependencies(
        transport = transport,
        jumpHosts = jumpHosts,
        probeTransport = probeTransport,
        vncTransport = app.skerry.shared.vnc.VncTcpTransport(),
        rdpTransport = buildRdpTransport(),
        // Speaker, headset, Bluetooth — what the RDP profile form offers to play on.
        audioOutputs = app.skerry.shared.audio.AndroidAudioOutputs(platform.context),
        hosts = hosts,
        vault = vault,
        credentials = credentials,
        knownHosts = knownHosts,
        trustedCas = trustedCas,
        // SSH key inspector/generator (BouncyCastle, shared JVM source set): fingerprints/generation in the Vault tab.
        keyGenerator = BouncyCastleSshKeyGenerator(),
        securityKeyService = securityKeys,
        agentPrompts = agentPrompts, securityKeyPrompts = securityKeyPrompts,
        // SSH certificate inspector (sshj): Vault → Certificates parses *-cert.pub.
        certificateInspector = certificateInspector,
        secretFiles = secretFiles,
        biometrics = biometrics,
        tunnels = tunnels,
        snippets = snippets,
        runbooks = runbooks,
        runbookRunner = runbookRunner,
        runbookHistory = runbookHistory,
        sync = sync,
        teams = teams,
        sessionShare = sharing.sessionShare,
        sharedSessions = sharing.sharedSessions,
        securityLog = securityLog,
        localAi = localAi,
        // Background power management (More -> Background & lock screen). The application
        // context, not this Activity: the setting outlives any one of them, and the pages it
        // opens are other apps' tasks. "Are there live sessions" is asked of the process-scoped
        // keep-alive bridge, so flipping the switch mid-session reaches the running service.
        keepAlivePower = AndroidKeepAlivePower(platform.context) {
            KeepAliveRuntime.bridge?.snapshotSessions()?.isNotEmpty() == true
        },
    )
}

// The transport can outlive a graph. Capture only the vault and the in-memory consent source.
private fun enabledForVault(vault: Vault, consent: () -> Boolean): () -> Boolean = { consent() && vault.isUnlocked }

/** Stable device identifier for vault records (provenance + sync LWW). */
private fun deviceId(dir: File): String {
    val file = File(dir, "device_id")
    if (file.exists()) return file.readText().trim()
    val id = UUID.randomUUID().toString()
    app.skerry.shared.io.PrivateConfig.writePrivateFile(file.toPath(), id.toByteArray())
    return id
}
