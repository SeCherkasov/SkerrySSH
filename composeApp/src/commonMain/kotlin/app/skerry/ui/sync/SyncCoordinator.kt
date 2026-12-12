package app.skerry.ui.sync

import app.skerry.shared.platformName
import app.skerry.shared.sync.AccountSummary
import app.skerry.shared.sync.MAX_ACCOUNT_ID_CHARS
import app.skerry.shared.sync.DeviceInfo
import app.skerry.shared.sync.DeviceLocalRecords
import app.skerry.shared.sync.RemoteDevice
import app.skerry.shared.sync.SyncClient
import app.skerry.shared.sync.SyncEngine
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncOutcome
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.sync.SyncSignal
import app.skerry.shared.team.TeamClient
import app.skerry.shared.sync.SyncStateStore
import app.skerry.shared.sync.InMemorySyncStateStore
import app.skerry.shared.sync.KeyedStateStore
import app.skerry.shared.sync.SyncSettings
import app.skerry.shared.sync.SyncSettingsStore
import app.skerry.shared.sync.WebAccessClient
import app.skerry.shared.vault.DataKey
import app.skerry.shared.vault.MasterKey
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultCrypto
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException

/**
 * App-level glue for self-hosted sync: ties [SyncClient], [VaultCrypto]
 * and the local [Vault] into register/login/sync operations for the UI. Zero-knowledge — master
 * password and dataKey never leave the device; only the SRP verifier and ciphertext go to the server.
 *
 * The masterKey derivation salt comes from accountId ([VaultCrypto.deriveSyncSalt]) — design §1 — so
 * another device can log in with one master password. Requires an unlocked vault (dataKey is needed
 * for the server wrap). [clientFactory] builds the network client for a URL (platform implementation,
 * KtorSyncClient on JVM/Android).
 */
class SyncCoordinator(
    private val clientFactory: (serverUrl: String) -> SyncClient,
    private val crypto: VaultCrypto,
    private val vault: Vault,
    private val configStore: SyncConfigStore = InMemorySyncConfigStore(),
    /** Where the reactivation rebuilds this device still owes are persisted (see [ReconcileDebtStore]). */
    private val debtStore: ReconcileDebtStore = InMemoryReconcileDebtStore(),
    private val syncState: SyncStateStore = InMemorySyncStateStore(),
    private val deviceIdProvider: () -> String = { randomDeviceId(crypto) },
    private val deviceName: String = "Skerry device",
    /**
     * Called when login adopts an account dataKey different from the local one ([Vault.adoptDataKey]
     * returned true), i.e. the vault dataKey changed. The biometric artifact (`vault.bio`) is wrapped
     * under the old key and would now yield the wrong key on fingerprint unlock, so the platform
     * resets biometrics (the user re-enables it under the new key). A silent re-wrap is impossible —
     * it needs a system fingerprint prompt. No-op on a device without biometrics.
     *
     * Returns `true` if biometrics was enabled and had to be reset — then the coordinator raises
     * [biometricResetNeeded] and the UI prompts to re-enroll (outside onboarding, biometrics is
     * enabled before connect, so the reset would otherwise be silent). During onboarding there's no
     * biometrics yet — the callback returns `false` and the flag stays down.
     */
    private val onDataKeyAdopted: () -> Boolean = { false },
    /**
     * Whether quick pairing takes the master password first. True on a trusted device (issue #398):
     * the vault there opens with nobody's password, and a pairing code hands over the account key.
     */
    private val pairingNeedsPassword: () -> Boolean = { false },
    /**
     * Called after a successful sync when something was pulled from the server ([SyncOutcome.pulled] >
     * 0). List managers (hosts/snippets/tunnels/known-hosts) hold records in memory and don't see what
     * sync wrote to the vault directly — without this callback synced data doesn't appear on screen
     * until a reopen. The platform wires a manager reload here (on the main thread).
     */
    private val onSynced: suspend (Set<RecordType>) -> Unit = {},
    /**
     * Called with [SyncOutcome.rejected] when a cycle refused records the server handed back — ones
     * that do not authenticate under the account key or would re-type a record. The vault keeps its
     * own copy either way, so nothing on screen changes; the platform records it in the security log.
     */
    private val onRecordsRejected: (Int) -> Unit = {},
    /**
     * Factory for one sync cycle over the active client — injection point for [runSync] tests (see
     * [SyncRunner]). `null` (prod) — the real [SyncEngine] over vault/cursor/settings.
     */
    engineFactory: ((SyncClient) -> SyncRunner)? = null,
    /** Health-ping poll period — test injection point (prod keeps [HEALTH_POLL_MS]). */
    healthPollMs: Long = HEALTH_POLL_MS,
) {
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Disabled)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val uiCatalogs = app.skerry.ui.vault.VaultCatalogReloader(vault, emptyList())
    private val catalogRefresh = SyncedCatalogRefresh(vault, ::publishCatalogs)

    private suspend fun publishCatalogs(types: Set<RecordType>) {
        if (RecordType.SETTINGS in types) refreshSyncSettings()
        onSynced(types)
        if (uiCatalogs.hasCatalogs) uiCatalogs.reload(types)
    }

    /** Publish a local import through the same managers and group projections as a pull. */
    internal suspend fun reloadLibrary() {
        val types = setOf(RecordType.HOST, RecordType.GROUP, RecordType.TUNNEL, RecordType.SNIPPET,
            RecordType.RUNBOOK, RecordType.LIBRARY_ORDER)
        publishCatalogs(types)
    }

    /** Status is conflated; UI projections must stay inside the reliable refresh-debt boundary. */
    fun registerCatalogs(catalogs: List<app.skerry.ui.vault.VaultCatalogReload>): () -> Unit = uiCatalogs.register(catalogs)

    /**
     * Raised when connecting adopted an account key and thereby reset enabled biometrics
     * ([onDataKeyAdopted] returned true). The UI shows a re-enroll prompt and clears the flag via
     * [acknowledgeBiometricReset]. Outside onboarding this is the only signal — otherwise the user
     * would silently lose fast unlock.
     */
    private val _biometricResetNeeded = MutableStateFlow(false)
    val biometricResetNeeded: StateFlow<Boolean> = _biometricResetNeeded.asStateFlow()

    /**
     * Connect paused on [SyncStatus.NeedsPasswordReplaceConfirm]: the params to re-run the connect once the
     * user confirms replacing the vault unlock password. Holds an owned password copy — wiped on confirm
     * (handed to the re-run, wiped in its finally), cancel, a superseding connect, and [close].
     */
    private class PendingReplace(
        val serverUrl: String,
        val accountId: String,
        val password: CharArray,
        val keepConnected: Boolean,
    )

    // Set under [opMutex] in doConnect; read/cleared from the UI thread (confirm/cancel/connect) and [close].
    // @Volatile for cross-thread visibility (doConnect runs on [scope]); the status flips to
    // NeedsPasswordReplaceConfirm only after the stash, and the UI acts on that status, so confirm/cancel
    // always observe a set value.
    @Volatile
    private var pendingReplace: PendingReplace? = null

    /**
     * A user-initiated linking operation ([connect]/[claimPairing]/[confirmPasswordReplace]) is in flight.
     * What the double-submit guard reads — not [SyncStatus.Busy], which the silent keep-connected restore
     * ([restoreSession]) raises just the same: a restore that happened to start first turned the user's own
     * connect into a no-op, with nothing on screen to say the tap did anything (issue #278). Set on the
     * calling (main) thread before the launch; released by the operation ITSELF, the moment what it was
     * going to do is decided — in [activateSession], with the session live and the first cycle about to
     * publish it. What is left of the operation then needs no guard: [opMutex] serializes it and the
     * next connect simply queues behind it, instead of being dropped in silence (issue #328).
     * Failure and password-replace results release it before publication too, so an immediate retry
     * can queue behind their cleanup. The `finally` around each launch is the cancellation backstop.
     * @Volatile because the release runs on
     * [scope] and the guard reads it without the lock.
     *
     * Deliberately NOT keyed on the status alone: [_status] is written from a dozen places that never
     * took the guard — a background cycle on the previous session, [disconnect], [pauseForLock] — and any
     * of them landing in the window between [beginLinking] and the operation's own first status would
     * hand the guard back for an operation that has not begun.
     */
    @Volatile
    private var linkingInFlight = false

    /**
     * Which linking operation [linkingInFlight] currently stands for. A connect that pauses on the
     * confirmation publishes [SyncStatus.NeedsPasswordReplaceConfirm] and only then unwinds to its own
     * clear, so the user can confirm inside that window: without a token the confirmed re-run would raise
     * the flag and the paused connect's clear would drop it again, leaving the re-run running with the
     * guard down.
     */
    @Volatile
    private var linkingGeneration = 0

    // Both halves are read-modify-write across two threads (taken on the main thread, released on
    // [scope]), so the token check and the clear have to be one step: a whole beginLinking landing between
    // endLinking's read and its write would otherwise clear the guard for the operation that just took it.
    private val linkingLock = SynchronizedObject()

    /** Take the linking guard for a new operation; the token identifies it to [endLinking]. */
    private fun beginLinking(): Int = synchronized(linkingLock) {
        linkingInFlight = true
        linkingGeneration += 1
        linkingGeneration
    }

    /** Release the linking guard, unless another operation has taken it over since [beginLinking]. */
    private fun endLinking(generation: Int) = synchronized(linkingLock) {
        if (linkingGeneration == generation) linkingInFlight = false
    }

    /** Publish this attempt's result only after it can admit the caller's next linking action. */
    private fun reportLinkingResult(status: SyncStatus, linking: Int?) {
        if (linking != null) endLinking(linking)
        _status.value = status
    }

    // Guards the pending replace together with the status that advertises it. [pauseForLock] declines from
    // the main thread while [doConnect] is publishing from [scope], and the two orders in between are both
    // wrong: a decline that lands first leaves the ACCOUNT password stashed behind an already-locked vault,
    // and one that lands between the stash and the status puts the question on screen with nothing left
    // able to answer it (both buttons no-op on a null stash).
    private val pendingLock = SynchronizedObject()

    /**
     * Publish the pause: stash the connect's params under an owned copy of the password and put the
     * question on screen, as one step. Returns false when the vault locked first — there is nobody behind
     * the lock screen to ask, and nothing is stashed, so the caller resolves the connect itself.
     */
    private fun publishPendingReplace(
        serverUrl: String,
        accountId: String,
        password: CharArray,
        keepConnected: Boolean,
        linking: Int?,
    ): Boolean = synchronized(pendingLock) {
        if (lockPaused) return false
        clearPendingReplace() // a superseded pause's password is not left behind
        pendingReplace = PendingReplace(serverUrl, accountId, password.copyOf(), keepConnected)
        reportLinkingResult(SyncStatus.NeedsPasswordReplaceConfirm(serverUrl, accountId), linking)
        true
    }

    /**
     * Drop the pending replace, wiping the ACCOUNT password it kept. The wipe and the clear are one step
     * on purpose: a site that does only the second leaves that password in the heap with nothing left
     * pointing at it.
     */
    private fun clearPendingReplace() = synchronized(pendingLock) {
        pendingReplace?.password?.fill(' ')
        pendingReplace = null
    }

    // "What to sync" (account level) — stored as a SETTINGS record in the vault, synced by the same
    // sync (see [SyncSettings]). Read lazily from the vault: on a locked vault the store returns default.
    private val settingsStore = SyncSettingsStore(vault)

    // The payload-side half of the same filter: file-backed credentials name a location this device
    // owns and no other one can resolve, so they never travel in either direction (issue #174).
    private val deviceLocal = DeviceLocalRecords(vault)

    private val engineFactory: (SyncClient) -> SyncRunner = engineFactory
        // The engine knows only the session it syncs, and a session carries no server — so the cursor is
        // pinned to the link the cycle belongs to here, where it is known ([cursorKey], issue #242).
        ?: { c ->
            SyncRunner { s ->
                // No link means no session, and this runs inside one. Refuse rather than fall back to the
                // account id: that key is one nothing else reads any more, so a cycle filed under it would
                // strand its progress silently and re-pull everything for good. The failure surfaces on
                // the status like any other failed cycle.
                val key = cursorKey() ?: error("no active link for a live session")
                SyncEngine(
                    c,
                    vault,
                    KeyedStateStore(syncState, key),
                    settings = { settingsStore.load() },
                    deviceLocal = deviceLocal,
                ).sync(s)
            }
        }

    /** Sealing the refresh token under the vault dataKey for "keep connected" (see [SealedTokenCodec]). */
    private val tokens = SealedTokenCodec(crypto)

    /**
     * Current "what to sync" for the UI (WHAT SYNCS section). Refreshed from the vault via
     * [refreshSyncSettings] (call after unlock and when showing the screen) and automatically after
     * each successful sync that pulled records (another device may have changed it). [setSyncSettings]
     * writes it to the vault — the change goes to the server via the same live-push as other edits.
     */
    private val _syncSettings = MutableStateFlow(SyncSettings())
    val syncSettings: StateFlow<SyncSettings> = _syncSettings.asStateFlow()

    /**
     * The live session, the client it belongs to, the LINK it is on, and the generation they were
     * published in — one immutable value, because every pair of these that is read separately can be read
     * across a connect to another server (issue #240).
     */
    private class LiveSession(
        val client: SyncClient,
        val session: SyncSession,
        val epoch: Long,
        val link: ServerLink,
    )

    // @Volatile: written/read from independent coroutines on [scope] (Dispatchers.Default thread pool):
    // activateSession publishes, disconnect nulls, startWatch/startLocalPush/runSync read. Without it a
    // write on one thread isn't guaranteed visible to a read on another (JMM) — disconnect nulls the
    // reference while startWatch still sees a stale one and starts a watch on a dead client.
    @Volatile
    private var liveRef: LiveSession? = null

    // Read as two fields, a caller can be scheduled between them and pick up one server's client with
    // another server's session — a token of the account on one server sent to the other (issue #240).
    // One immutable reference cannot be observed half-replaced, so every reader below gets a pair that
    // agrees, with no lock of its own; publishing it stays under [syncMutex] like every other write here.
    private val client: SyncClient? get() = liveRef?.client
    private val session: SyncSession? get() = liveRef?.session

    /**
     * Which server the live session is on — what the reconcile guards and every per-link store key on.
     *
     * A session carries an account id and two tokens, never the URL they are valid at, so the coordinator
     * used to answer "which server is this session on?" by reading the saved config — a SEPARATE fact,
     * written by a store that can refuse the write. An activation that aborted in between (the reconcile's
     * clear throws, the link write is refused) left a live session on one link while both reconcile guards
     * evaluated another, and a cycle over a vault that owed its rebuild ran as if it owed nothing (#241).
     *
     * Read off the same snapshot as the session rather than kept beside it: a field of its own would be a
     * second read, and a reader landing between the two writes gets one server's session with the other's
     * link. Not derived from [SyncSession] because the client, not the session, is what knows the URL; not
     * from the config because that is the write that can fail.
     */
    private val activeLink: ServerLink? get() = liveRef?.link

    /**
     * TeamsCoordinator hook: team WS signals ([SyncSignal.Team]/[SyncSignal.Membership]) from the
     * shared `/sync` socket arrive here. Volatile for the same reason as [client]; called from the
     * watch coroutine.
     */
    @Volatile
    var onTeamSignal: ((SyncSignal) -> Unit)? = null

    /**
     * The team API of the live session, with the session itself — one accessor rather than two, so a
     * caller cannot end up holding a client and a session that belong to different servers (issue #240).
     * Null when sync isn't connected, or when the transport doesn't speak Teams.
     */
    fun currentTeamLink(): TeamLink? {
        val live = liveRef ?: return null
        val team = live.client as? TeamClient ?: return null
        return TeamLink(live.session, team, live.link.cursorKey)
    }

    /** The session-sharing relay of the live session, paired the same way as [currentTeamLink]. */
    fun currentShareLink(): ShareLink? {
        val live = liveRef ?: return null
        val relay = live.client as? app.skerry.shared.share.SessionShareClient ?: return null
        return ShareLink(live.session, relay)
    }

    /**
     * The live session alone. No production caller needs one without its client — pairing a session with a
     * client read separately is the bug this file spent issue #240 removing — so this exists for the tests
     * that assert whether a session survived a refresh, and stays `internal` to keep it that way.
     */
    internal fun currentSession(): SyncSession? = liveRef?.session

    /**
     * The client one attempt ([doConnect], [doClaimPairing], [doRestoreSession]) opened and has not
     * handed to [activateSession] yet — and the order it is released in.
     *
     * Two rules, and the second is why this is a type rather than a local `var`:
     * - whatever an attempt still owns is closed on every way out, so a failure does not strand a Ktor
     *   engine with its pool and threads for the life of the process (issue #308) — a wrong password is
     *   the common one, and the user retypes it;
     * - the release happens BEFORE the attempt's result reaches [_status]. A terminal status is the only
     *   signal a caller has that the attempt is over, so a `Failed` published while the client is still
     *   open is a lie for every caller, not only for the tests that wait on it and then assert the
     *   release (issue #365).
     */
    private inner class AttemptClient(private val linking: Int? = null) {
        private var client: SyncClient? = null

        /** Take ownership of a freshly opened client. */
        fun opened(c: SyncClient): SyncClient = c.also { client = it }

        /** The hand-off: from here the live session owns the client and [disconnect] is what closes it. */
        fun handedOver() {
            client = null
        }

        /**
         * Give back what is still owned, if anything. Idempotent — the `finally` calls it after every path.
         *
         * NonCancellable, like the superseded-client close in [activateSession]: the backstop runs from a
         * `finally` that a cancelled connect reaches too ([close] cancels the scope mid-flight), and a
         * `close` that suspends would then resume straight into a [CancellationException] — leaving the
         * field cleared and the engine open, which is the leak this exists to prevent. Today's clients
         * never suspend there, so this is the guard for the first one that does.
         *
         * That first one would also widen a second window: [report] runs the close while the attempt's key
         * material is still live (the wipes are in each caller's `finally`, behind the status). A
         * non-suspending `HttpClient.close()` makes that residency microseconds; a `close` that waits on
         * the network would not, and the wipes would have to move ahead of the report.
         */
        suspend fun release() {
            val owned = client ?: return
            client = null
            withContext(NonCancellable) { runCatching { owned.close() } }
        }

        /** Report the attempt's result, with everything it owned already given back. */
        suspend fun report(status: SyncStatus) {
            release()
            reportLinkingResult(status, linking)
        }
    }

    // Own scope: network operations must not depend on a composable's lifecycle. On mobile the form
    // recomposes on [status]: as soon as connect() sets Busy the form leaves composition, and if the
    // launch used its rememberCoroutineScope the operation would cancel mid-flight. Launching here
    // avoids that; Argon2id (heavy) also runs off the main thread on Dispatchers.Default.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Server availability via health ping — a dedicated poller with its own client (see
    // [ServerHealthMonitor]); lives for the coordinator's lifetime, holds UNKNOWN while target is null.
    private val health = ServerHealthMonitor(clientFactory, scope, initialTarget = configStore.load()?.serverUrl, pollMs = healthPollMs)

    /**
     * Server availability via health ping (see [ServerReachable]). Updated by the [health] poller
     * independently of the session — the indicator is honest even with a locked vault.
     */
    val serverReachable: StateFlow<ServerReachable> get() = health.reachable

    // Subscription to server change notifications (WS `/sync`): while alive, every remote change
    // arrives as a push signal and pulls the delta, without a manual "Sync". One per session; a new
    // connect and disconnect cancel it. null = live-pull inactive (manual sync only). cancel/join/new
    // job replacement only under [opMutex] (activateSession/disconnect).
    @Volatile
    private var watchJob: Job? = null

    // Subscription to local vault changes ([Vault.localChanges]): an edit/add/delete on this device,
    // debounced, triggers a sync (push) so the change flies to the server itself, and from there via a
    // WS signal to other devices (live-sync). One per session; cancelled in disconnect and replaced on
    // reconnect — also strictly under [opMutex].
    @Volatile
    private var pushJob: Job? = null

    // Backoff retry after a sync that failed with NETWORK (see [scheduleNetworkRetry]). Every tick
    // rechecks lockPaused/session/status, so the loop also exits by itself when the failure is gone
    // or nothing is left to sync; session turnover (activateSession/stopSubscriptions/dead refresh)
    // additionally cancels it (no join needed) so a sleeping loop with an escalated backoff can't
    // outlive its session and slow-roll the first retry of the next one. Scheduled only under [syncMutex].
    @Volatile
    private var retryJob: Job? = null

    // Bumped whenever the published session is replaced or torn down: which generation of the session the
    // live subscriptions belong to. The watch loop re-reads [session] on every attempt (a mid-session token
    // rotation has to reach the next handshake), so a loop of the PREVIOUS session that wakes after a new
    // one is published would otherwise hand the new server's tokens to the old server's client — cancelling
    // it doesn't help, since cancellation only lands at a suspension point and the read isn't one (issue
    // #240). Read together with [session] under [syncMutex], which is what makes the pair atomic against
    // [activateSession]'s publish.
    @Volatile
    private var sessionEpoch: Long = 0

    // The link THIS coordinator actually started a reactivation reconcile for (records dropped, cursor
    // reset) — the permission [retireDischargedDebt] needs before it may retire a recorded debt.
    // The debt alone isn't enough: it is recorded before the vault is touched, so it can stand while
    // nothing was cleared. It names the link rather than being a bare flag because the debt is keyed on
    // one: with the same account id on two servers, a rebuild that ran for one of them says nothing about
    // a session on the other, and reading it as permission there would sync a vault that still owes its
    // rebuild and retire a debt nothing discharged (issue #172). It does not outlive this coordinator's
    // stay on that link either — an activation ([activateSession]) or a sync cycle ([retireDischargedDebt])
    // on another one ends it, because both refill the vault the rebuild emptied, and the arming is a
    // statement about the vault. Every read and write is under [syncMutex].
    @Volatile
    private var armedFor: ServerLink? = null

    // Links this device owes a reactivation rebuild to — the in-memory half of [debtStore], which holds the
    // same set across restarts. A login that reports `reactivated` records the debt here and on disk before
    // anything that can still fail ([rememberReactivation]); it is dropped only by the reconcile that
    // discharges it, once a sync cycle over the rebuilt vault has actually succeeded ([retireDischargedDebt]).
    // Neither a connect to another link nor a [disconnect] may take it: the first saves a config that has no
    // room for it and the second rebuilds nothing, while the server reports the reactivation exactly once
    // (issues #168, #170). Memory is written first and unconditionally — a refused disk write must not also
    // lose the signal for this process. Replaced whole rather than mutated; every write is under [syncMutex],
    // which is also what serializes the read in [reconcileOwed] (reached from sync cycles that hold no
    // [opMutex]). The [doConnect]/[restoreSession] reads run under [opMutex] alone, and @Volatile is what
    // publishes the field across those coroutines.
    @Volatile
    private var reconcileDebts: Set<ServerLink> = debtStore.load()

    // Set by [pauseForLock], cleared by [resumeAfterUnlock]: which of the two the coordinator should end
    // up obeying when they queue up behind a long operation holding [opMutex], regardless of the order
    // their coroutines get dispatched in.
    @Volatile
    private var lockPaused = false

    // Serializes all sync cycles: launched by activateSession, manual syncNow, WS live-pull (watchJob),
    // and auto-push of local edits (pushJob) — on Dispatchers.Default they'd otherwise run in parallel
    // and race on the cursor ([syncState]) and [_status] (two engines read cursor=N, both write
    // cursor=M, status reflects "whoever finished last"). LWW and the vault lock would protect data,
    // but cursor/status would desync. One sync at a time.
    private val syncMutex = Mutex()

    // Serializes session-lifecycle operations: doConnect/doClaimPairing/restoreSession (assigning
    // client/session + restarting watch/push) and disconnect (stopping them + closing the client).
    // Without it a disconnect slipping between the network register and publishing client would leave a
    // live Ktor client and a running watch after "disconnect". Lock order invariant: opMutex first,
    // syncMutex only inside it (runSync/disconnect) — otherwise deadlock.
    private val opMutex = Mutex()

    // Serializes startPairing: a double-tap on "Link a device" must not spawn multiple live pairing
    // sessions on the server — each is independently valid until TTL and widens the attack window.
    // tryLock: a second concurrent call returns null immediately (the UI just won't show a second code).
    private val pairMutex = Mutex()

    init {
        migrateLegacyReconcileMarker()
        // Restore the link after a restart: no session/tokens in memory, but show the saved
        // server/account as Configured — the UI offers "reconnect" with one password, no retyping.
        // Disconnect erases the config → back to Disabled.
        configStore.load()?.let { _status.value = SyncStatus.Configured(it.serverUrl, it.accountId) }
        // Self-heal on the server coming back into reach. The first sync after a display unlock often
        // races the radio waking up from Doze and fails with NETWORK; nothing else retries it (WS
        // signals need a remote change, push needs a local edit), so the status would park on Failed
        // ("Sync error") indefinitely. When the health ping transitions to REACHABLE: a live session
        // with a network-failed status re-syncs; no session retries the silent keep-connected restore
        // (its own network failure parks on Configured the same way — restoreSession no-ops unless it
        // actually applies). Skipped while the vault lock has live sync paused.
        scope.launch {
            var previous = health.reachable.value
            health.reachable.collect { now ->
                val cameUp = now == ServerReachable.REACHABLE && previous != ServerReachable.REACHABLE
                previous = now
                if (!cameUp || lockPaused) return@collect
                if (session != null) {
                    if ((_status.value as? SyncStatus.Failed)?.reason == SyncFailureReason.Network) runSync()
                } else {
                    restoreSession()
                }
            }
        }
    }

    val isConfigured: Boolean get() = configStore.load() != null

    /** Saved link (to prefill the reconnect form with server/account). */
    val savedConfig: SyncConfig? get() = configStore.load()

    /**
     * Stop the coordinator's background work (health poller, watch/push, in-flight operations) —
     * process/test teardown. Does not touch the saved link (that's [disconnect]).
     */
    fun close() {
        clearPendingReplace()
        scope.cancel()
    }

    /**
     * Connect the device to an account with the master password — one action instead of separate
     * "register"/"login" (no "account already exists" vs "no account" dead ends): try to register a new
     * account, on collision (`CONFLICT`) log into the existing one. Fire-and-forget launch,
     * progress/result via [status]. [keepConnected] stores the refresh token (sealed under the dataKey)
     * for silent restore after a restart.
     *
     * Register makes the local dataKey the account key; logging into an existing account instead adopts
     * the account key (see [doConnect]).
     */
    fun connect(serverUrl: String, accountId: String, masterPassword: CharArray, keepConnected: Boolean = false) {
        // Guard against a double launch: a repeat click while the previous connect/claim is still
        // deciding would spawn a second Ktor client (pool/socket leak) and a status race. Calls come from UI
        // handlers on the main thread, so check-then-set without CAS is enough (like panel busy flags).
        if (linkingInFlight) {
            masterPassword.fill(' ')
            return
        }
        val linking = beginLinking()
        // Set Busy synchronously, before launch: the onboarding form disables "Skip" on Busy. If we set
        // Busy only in doConnect's first line, a dispatch window would remain where the status is still
        // Disabled and Skip is active: proceeding to biometric enroll, the user would wrap it under a key
        // that connect then replaces (account-key adoption race).
        _status.value = SyncStatus.Busy
        // A fresh connect supersedes any pending vault-password-replace confirmation: wipe its kept password.
        clearPendingReplace()
        // Copy synchronously and wipe the original before launch: the coroutine starts on
        // Dispatchers.Default not immediately, and the caller may wipe the array first — otherwise
        // deriveMasterKey would get an empty password (TOCTOU). The copy is owned by [doConnect] and
        // wiped in its finally.
        val owned = masterPassword.copyOf()
        masterPassword.fill(' ')
        scope.launch {
            try {
                opMutex.withLock { doConnect(serverUrl, accountId, owned, keepConnected, linking = linking) }
            } finally {
                // [doConnect] wipes the copy it was handed; this covers the connect that never got that
                // far — cancelled while queued on [opMutex], with the password resident. A cancel that
                // lands before the body is entered runs no `finally` at all and is not covered here;
                // only [close] cancels this scope, and nothing in the app calls it.
                owned.fill(' ')
                endLinking(linking)
            }
        }
    }

    // Under [opMutex] (see connect): session activation must not race with disconnect.
    // [linking]: the operation this connect is, if it is a user-initiated one — [activateSession] releases
    // its guard once the session is live.
    private suspend fun doConnect(serverUrl: String, accountId: String, masterPassword: CharArray, keepConnected: Boolean, allowPasswordReplace: Boolean = false, linking: Int? = null) {
        _status.value = SyncStatus.Busy
        val dataKey = vault.exportDataKey()
        if (dataKey == null) {
            masterPassword.fill(' ')
            reportLinkingResult(SyncStatus.Failed(SyncFailureReason.VaultLocked), linking)
            return
        }
        // Keep key material in outer vars to wipe it in finally (zero-knowledge: masterKey is the
        // Argon2id output, authKey is SRP material; no reason to hold them in heap until GC).
        var masterKey: MasterKey? = null
        var authKey: ByteArray? = null
        // The client this connect opens, and the release that has to precede every status it
        // publishes (see [AttemptClient], issues #308 and #365).
        val attempt = AttemptClient(linking)
        try {
            // Argon2id inside try: heavy and may throw (up to OutOfMemoryError) — otherwise the password
            // wouldn't be wiped (finally) and the status would be stuck on Busy forever.
            val mk = crypto.deriveMasterKey(masterPassword, crypto.deriveSyncSalt(accountId)).also { masterKey = it }
            val ak = crypto.deriveAuthKey(mk).also { authKey = it }
            val deviceId = configStore.load()?.takeIf { it.accountId == accountId }?.deviceId ?: deviceIdProvider()
            val device = DeviceInfo(deviceId, deviceName, platformName)
            val syncClient = attempt.opened(clientFactory(serverUrl))

            // The account (remote) password is the single source of truth: every device shares one
            // account dataKey wrapped under it, so a synced device MUST unlock with the account password.
            // [matchesVault] — is the typed password THIS vault's own unlock password? — decides the flow
            // and whether the unlock password changes (issue #28). verifyPassword runs Argon2id over the
            // vault salt; a rare user-initiated connect, so the extra derivation is acceptable.
            val matchesVault = vault.verifyPassword(masterPassword.copyOf())
            val link = ServerLink(serverUrl, accountId)
            var adoptedKey = false
            // Set when the server reports this device was revoked and this login reactivated it: the vault
            // may still hold records the server purged while we were locked out, so we must re-mirror the
            // server before the first push (see [activateSession]'s clearLocalRecords).
            var reactivated = false
            val newSession: SyncSession = if (matchesVault) {
                // Establish the account under the vault's own password: register a new one (publishes our
                // dataKey), or on CONFLICT log into our existing account and adopt its key. Adopting here
                // never changes the unlock password (same password, at most a new dataKey → full re-pull).
                try {
                    syncClient.register(accountId, ak, crypto.wrapDataKey(mk, dataKey), device)
                } catch (e: SyncException) {
                    // CONFLICT: the account is already there. FORBIDDEN: the instance refuses NEW accounts
                    // (closed registration, or the account cap) and answers before it ever looks at the id,
                    // so an existing account gets the same 403. Both mean the account, if it exists, is
                    // reachable only through login.
                    if (e.kind != SyncException.Kind.CONFLICT && e.kind != SyncException.Kind.FORBIDDEN) throw e
                    val s = try {
                        syncClient.login(accountId, ak, device)
                    } catch (failure: SyncException) {
                        // A 401/404 after a 403 is ambiguous, and the server keeps it that way on purpose
                        // (it hides "no such account" behind the wrong-password shape): either there is no
                        // account on an instance that won't create one, or the account password was rotated
                        // from another device and this vault still holds the old one. Reporting only the 403
                        // would misname the second case — the refusal may be "registration limit reached",
                        // which says nothing about a password — so the failure names both and carries the
                        // server's own sentence as its detail. Every other login failure (throttled,
                        // network, 5xx) is a fact of its own and survives untouched, as does the CONFLICT
                        // path, where a 401 is an ordinary wrong password.
                        if (e.kind == SyncException.Kind.FORBIDDEN &&
                            (failure.kind == SyncException.Kind.UNAUTHORIZED || failure.kind == SyncException.Kind.NOT_FOUND)
                        ) {
                            attempt.report(SyncStatus.Failed(SyncFailureReason.RegistrationRefusedSignInFailed, e.message))
                            return
                        }
                        throw failure
                    }
                    reactivated = s.reactivated
                    if (reactivated) rememberReactivation(link)
                    // Same password on both sides: nothing to re-wrap, only a possible key change.
                    when (adoptAccountDataKey(syncClient, s, mk, masterPassword.copyOf())) {
                        KeyAdoption.Adopted -> adoptedKey = true
                        KeyAdoption.AlreadyOurs -> Unit // our own key came back — an ordinary reconnect
                        // The login above already proved the typed password IS the account password, so
                        // the account's wrap must open under it. One that doesn't means the account's
                        // records are encrypted under a dataKey this device doesn't have (the wrap and
                        // the verifier disagree — corrupted or partially restored server state; a
                        // rotation can't do it, the server writes both in one transaction). Connecting
                        // would pull records we can't decrypt and push records no other device can, with
                        // nothing on screen to say so — issue #133.
                        KeyAdoption.Undecryptable -> {
                            attempt.report(SyncStatus.Failed(SyncFailureReason.AccountKeyNotAdopted))
                            return
                        }
                    }
                    s
                }
            } else if (!allowPasswordReplace) {
                // Typed password isn't this vault's. Never register — creating an account under a non-vault
                // password permanently splits the local unlock password from the account password (issue
                // #28's root cause). The only valid intent is joining an EXISTING account under its own
                // password, which re-keys this vault to that password. Log in to verify it's a real account
                // password (don't prompt on a wrong one), then pause for the user to confirm the change.
                val s = try {
                    syncClient.login(accountId, ak, device)
                } catch (e: SyncException) {
                    // The server hides "no such account" behind a wrong-password shape — both surface as
                    // Unauthorized (the UI hint tells the user to use their vault password).
                    if (e.kind == SyncException.Kind.UNAUTHORIZED || e.kind == SyncException.Kind.NOT_FOUND) {
                        attempt.report(SyncStatus.Failed(SyncFailureReason.Unauthorized))
                        return
                    }
                    throw e
                }
                // Verified only — this client is released below, before the pause reaches the status,
                // and the confirmed re-run opens its own. Stash the connect params + password and ask
                // the UI to confirm (finally still wipes mk/authKey/dataKey/password).
                //
                // The verify above is a full SRP login: it reactivates a revoked device server-side and
                // consumes the one-shot signal, so the confirmed re-run's login reports an ordinary live
                // device and only what is recorded here reaches it. The debt is recorded whether or not
                // this device is linked — it belongs to the link, not to the config, and declining the
                // password is an answer about the password, not about the revocation ([cancelPasswordReplace]).
                if (s.reactivated) rememberReactivation(link)
                // The verify is all this client was for, and the pause is a status like any other:
                // release before publishing it, not in the finally behind it (issue #365).
                attempt.release()
                if (!publishPendingReplace(serverUrl, accountId, masterPassword, keepConnected, linking)) {
                    // The vault locked while this connect was on the network (the lock has no idea one is
                    // in flight, and a sync connect does not defer the idle timer). Fall back to the saved
                    // state rather than asking a question nobody can see — the reactivation debt above is
                    // already recorded, and the user reconnects after unlocking.
                    attempt.report(
                        configStore.load()?.let { SyncStatus.Configured(it.serverUrl, it.accountId) }
                            ?: SyncStatus.Disabled,
                    )
                }
                return
            } else {
                // Confirmed ([confirmPasswordReplace]): log into the existing account and adopt its key,
                // re-keying this vault to the account password (the intended, consented password change).
                val s = syncClient.login(accountId, ak, device)
                // Normally the reactivation was reported to the paused connect's verify login and cleared
                // server-side there, so it reaches this second login only as a debt in memory. This session
                // is read too — a device revoked again while the confirmation was on screen.
                reactivated = s.reactivated || link in reconcileDebts
                if (reactivated) rememberReactivation(link)
                when (adoptAccountDataKey(syncClient, s, mk, masterPassword.copyOf())) {
                    KeyAdoption.Adopted -> adoptedKey = true
                    // The account key already IS ours (registered here, then the vault password was changed
                    // locally): adoptDataKey keeps the meta in that case, so the unlock password would stay
                    // the local one and diverge from the account — re-wrap it explicitly instead.
                    KeyAdoption.AlreadyOurs -> if (!vault.rewrapUnder(masterPassword.copyOf())) {
                        attempt.report(SyncStatus.Failed(SyncFailureReason.VaultRekeyFailed))
                        return
                    }
                    // The replace the user confirmed did NOT happen (the account wrap didn't open). Connecting
                    // now would claim a password change that isn't there, on records we can't decrypt.
                    KeyAdoption.Undecryptable -> {
                        attempt.report(SyncStatus.Failed(SyncFailureReason.AccountKeyNotAdopted))
                        return
                    }
                }
                s
            }

            // keep-connected: seal the refresh token under the current vault dataKey (adopting the
            // account key above may have changed it) — otherwise restoreSession can't open it.
            val sealed = if (keepConnected) {
                vault.exportDataKey()?.let { dk -> try { tokens.seal(dk, newSession.refreshToken) } finally { dk.zeroize() } }
            } else null
            // Full re-pull (reset cursor to 0) only when the dataKey changed, i.e. login adopted a
            // different account key (adoptedKey). After a vault reset/recreate the local vault is empty
            // and/or under a new key while the saved cursor ([SyncStateStore]) is from the last session
            // — without the reset, `pull since tip` would skip server records (pulled==0 ⇒ no onSynced).
            // Recreate always yields a new random dataKey, so adoptedKey catches it. A normal reconnect
            // with the same key (adoptedKey=false) is incremental: otherwise every connect would force a
            // full re-pull of all history — extra load and a rebroadcast amplifier for old tombstones.
            // The cursor is now persistent ([FileSyncStateStore]), so a process restart also continues
            // incrementally; the reset path is doubly guarded — cursor reset in [disconnect]
            // (onVaultReset) and adoptedKey.
            // A reactivated (formerly revoked) device forces a full re-pull like an adopted key, and first
            // discards its pre-revocation records so a stale live copy can't re-push a server-purged record.
            // The server reports `reactivated` only once (it clears revocation on this verify), so a debt
            // recorded earlier counts the same: raised by [rememberReactivation] the moment a login reported
            // it — this launch or any before it — or left standing by a reconcile that was interrupted
            // before its first sync succeeded. Matched on the whole link, like the write: a debt owed for
            // this account on another server says nothing about this one, and paying it here would rebuild
            // a vault nobody purged records from.
            val mustReconcile = reactivated || link in reconcileDebts
            attempt.handedOver()
            activateSession(
                syncClient,
                newSession,
                SyncConfig(serverUrl, accountId, deviceId, keepConnected, sealed),
                resetCursor = adoptedKey || mustReconcile,
                clearLocalRecords = mustReconcile,
                linking = linking,
            )
        } catch (e: CancellationException) {
            throw e // don't swallow cancellation — it would break structured concurrency
        } catch (e: SyncException) {
            attempt.report(syncFailure(e))
        } catch (e: Exception) {
            // Unexpected (e.g. vault.unlockWithDataKey threw I/O while adopting the key) — otherwise the
            // exception would go silently to the SupervisorJob and the status stuck on Busy forever.
            attempt.report(SyncStatus.Failed(SyncFailureReason.ConnectFailed, e.message))
        } finally {
            // Wipe all derived key material and the password (zero-knowledge): masterKey/authKey are
            // subkeys, dataKey a copy from exportDataKey (the live key stays with the vault). Idempotent.
            masterPassword.fill(' ')
            masterKey?.zeroize()
            authKey?.fill(0)
            dataKey.zeroize()
            // The backstop: a path that neither reported nor handed over (a throw between the two,
            // a cancellation) still gives the engine back. Every path that publishes a status has
            // released through it already, and from the hand-off on the client belongs to the live
            // session and is closed by `disconnect`.
            attempt.release()
        }
    }

    /**
     * Shared tail of activating a session (from [doConnect]/[doClaimPairing]/[restoreSession]):
     * publish client/session, optionally drop pre-revocation records ([clearLocalRecords] — a reactivated
     * device rebuilds from the server), reset the cursor ([resetCursor] — full re-pull cases: adopted
     * account key, freshly paired device, reactivation), save the link, point the health ping at its
     * server, and start the initial sync + live subscriptions (watch/push).
     *
     * Call only under [opMutex]: assigning client/session and cancel/join/replacing subscriptions race
     * with [disconnect] — the mutex serializes activation and teardown as a whole. For [restoreSession]
     * setting the health target is a no-op (URL unchanged; StateFlow dedups equal values).
     */
    private suspend fun activateSession(
        syncClient: SyncClient,
        newSession: SyncSession,
        config: SyncConfig,
        resetCursor: Boolean,
        clearLocalRecords: Boolean = false,
        /**
         * The linking operation this activation belongs to, if it is one ([restoreSession] and
         * [doChangeAccountPassword] never take the guard and pass `null`). Released below, as soon as the
         * operation's own result is on screen.
         */
        linking: Int? = null,
    ) {
        // Publish and reconcile in ONE [syncMutex] section. Publishing is what makes a session syncable,
        // and the reconcile below is what makes it safe to sync: split into two sections, the mutex is
        // free in between, and any cycle that wins it there (the previous session's watch/push, a manual
        // syncNow, a retry tick — all of which read the live [client]/[session] fields) runs over the
        // just-published session with the vault not yet cleared and the debt not yet recorded, so even
        // [reconcileOwed] cannot see that it must stand down. That cycle pushes the pre-revocation
        // records: issue #142 again, through a narrower window.
        //
        // Sharing the lock with the 401 recovery ([refreshSessionLocked]) is the other reason it is held
        // here at all: that path rotates/nulls the session and rewrites the config under syncMutex only,
        // and a refresh in flight would otherwise resolve after this activation and clobber the session
        // and config it just published.
        //
        // Lock order holds: we're under opMutex, syncMutex nests inside it.
        val link = ServerLink(config.serverUrl, config.accountId)
        var superseded: SyncClient? = null
        try {
            syncMutex.withLock {
                superseded = client?.takeIf { it !== syncClient }
                // The arming answers for the link it was rebuilt for. This activation publishes another
                // one, so drop a permission that names anything else BEFORE the session goes live —
                // [reconcileLocked] re-arms below once its own clear has run.
                if (armedFor != link) armedFor = null
                // The previous session's subscriptions end here, in the very section that replaces the
                // fields they read — not in startWatch/startLocalPush below, which an activation that
                // aborts on the reconcile never reaches. The epoch is what actually stops them:
                // cancellation lands only at a suspension point, and the watch loop's re-read of
                // [session] is not one, so a loop between two of them would still pick up the session
                // published here and hand it to the client of the server it came from (issue #240).
                sessionEpoch += 1
                watchJob?.cancel() // cancel only — the join stays in startWatch, under opMutex
                pushJob?.cancel()
                liveRef = LiveSession(syncClient, newSession, sessionEpoch, link)
                // A retry loop armed for the previous session must not carry its escalated backoff into
                // this one — the fresh session's first network failure re-arms from the minimum.
                retryJob?.cancel()
                // Uncaught on purpose: a clear that throws must abort the activation before it starts
                // the subscriptions — a session that owes a reconcile has nothing to subscribe for, and
                // the unlock redo ([resumeAfterUnlock]) is what finishes it, on a coordinator whose
                // subscriptions the cancel above has already stood down.
                if (clearLocalRecords) {
                    reconcileLocked(config)
                } else {
                    if (resetCursor) syncState.setCursor(link.cursorKey, 0)
                    configStore.save(config)
                    // Keep the arming only for an activation of the SAME link that still owes the debt it
                    // is the permission to retire. A re-activation that doesn't reconcile
                    // ([doChangeAccountPassword]) can land on a standing debt — a reconcile that ran here
                    // but whose retiring write was refused — and the records it dropped stay dropped;
                    // disarming there would make [reconcileOwed] refuse every later cycle, including the
                    // one that would finally retire it. The link itself was already settled above — what
                    // is left here is the debt: an arming whose debt is gone has nothing to retire.
                    armedFor = armedFor?.takeIf { it in reconcileDebts }
                }
            }
            health.setTarget(config.serverUrl)
            // The operation is decided here: the session is live, the link is saved, the reconcile has
            // run. Everything left — this first cycle, the subscriptions, the superseded client's socket
            // pool — is tail work no observer can tell apart from being connected, and a connect issued
            // on the strength of what it publishes used to hit a guard nothing on screen accounted for
            // and be dropped in silence (issue #328). Released BEFORE the cycle publishes, not after:
            // whoever is woken by that status must find the guard already down. A repeat click landing
            // inside the cycle costs one redundant connect, which [opMutex] serializes; a double click
            // is long over by the time an activation gets this far.
            //
            // Released here rather than off the status itself: [_status] is written by a dozen paths that
            // never took the guard — a cycle on the session this one replaces, [disconnect], the
            // auto-lock — and any of them would otherwise hand back a guard that is not theirs.
            if (linking != null) endLinking(linking)
            // The debt recorded above is retired by the sync cycle itself ([retireDischargedDebt]) — not
            // here, because a first cycle that fails leaves it to a later retry to finish the reconcile.
            runSync()
            startWatch()
            startLocalPush()
        } finally {
            // Reconnecting over a live session (switching accounts, a confirmed password replace) leaves
            // the previous Ktor client with its socket pool: only disconnect used to close one. In a
            // `finally` because the reconcile above can throw — on a path the UI invites the user to
            // retry, which used to leak a client and its threads per attempt (issue #241).
            //
            // No syncMutex: nothing can still pick this client up (it was replaced under that lock
            // before anything suspended here), and taking it would hold opMutex uncancellably for the
            // length of an in-flight cycle — long enough to keep a vault auto-lock waiting. The old
            // subscriptions were cancelled in the same section, and on the path that reaches here
            // normally they have already been joined. NonCancellable so a cancelled activation still
            // gives the socket pool back.
            val old = superseded
            if (old != null) {
                withContext(NonCancellable) { runCatching { old.close() } }
            }
        }
        // The vault may have locked while this operation held opMutex: [pauseForLock] then ran first,
        // found no session to stop and left the flag for us. Undo the live half right here — otherwise
        // the subscriptions just published would outlive the lock with nothing left to cancel them.
        if (lockPaused) {
            stopSubscriptions()
            _status.value = SyncStatus.Configured(config.serverUrl, config.accountId)
        }
    }

    /**
     * Persist the reactivation reconcile intent the moment the server reports it, before anything that can
     * still fail.
     *
     * The server clears the revocation on the SRP verify that reports `reactivated` and never reports it
     * again, while the intent used to be written only by [reconcileLocked], at the end of a connect that
     * reached its session. Everything in between dropped the signal for good: an account wrap that doesn't
     * open, a failed local re-key, a dropped connection while adopting the key. The next connect then looked
     * like an ordinary incremental reconnect — the vault was never rebuilt and the records the account
     * purged while this device was revoked were pushed back (issue #168; issue #142 through another door).
     *
     * The debt is charged to the LINK and kept beside the config rather than on it ([ReconcileDebtStore]):
     * a connect that never reached a session must not leave a link behind (the password-replace pause is
     * the sharp case — the user can still decline it), and the one saved link cannot hold the intent of
     * another one, which is how a later connect to a different server used to drop it (issue #170).
     *
     * A store that refuses the write fails the connect (uncaught, like [reconcileLocked]'s): a device that
     * cannot record what it owes must not go on to sync as if it owed nothing.
     *
     * The cost of the earlier write is a longer wait between "the rebuild is owed" and "the rebuild runs":
     * the debt can now sit through a failed connect and everything the user does after it, and the clear
     * that eventually discharges it takes every sync-capable record with it, including ones created since
     * (they were never pushed — the connect failed). The alternative is worse and silent: records the
     * account purged coming back on every device.
     *
     * Under [syncMutex] like every other debt write — a cycle of the session this connect is about to
     * supersede retires the same debt ([retireDischargedDebt]). Called from [doConnect] under [opMutex],
     * which [syncMutex] nests inside.
     */
    private suspend fun rememberReactivation(link: ServerLink) {
        syncMutex.withLock { recordDebt(link) }
    }

    /**
     * Record a reconcile debt: in memory first and whatever happens next, because the disk write can be
     * refused (a full disk) and the server never reports the reactivation twice — a debt this process knows
     * about still stops the cycle that would push purged records back ([reconcileOwed]).
     *
     * Throws whatever the store throws: every caller treats a refused write as a failure of the operation
     * it is part of, never as a debt that quietly went away. Call under [syncMutex] — or from `init`, where
     * no cycle exists yet to race it.
     */
    private fun recordDebt(link: ServerLink) {
        // A fresh obligation on this link revokes the permission an earlier rebuild left there: the records
        // THIS debt is about are in the vault now, whatever an earlier rebuild dropped. Without it, a device
        // revoked a second time on a link whose retiring write was refused would carry the old arming into
        // the new debt, and a reconcile that then failed on the clear would sync anyway ([reconcileOwed]).
        // [reconcileLocked] arms again a few lines later — once its own clear has actually run.
        if (armedFor == link) armedFor = null
        reconcileDebts = reconcileDebts + link
        debtStore.save(reconcileDebts)
    }

    /**
     * Retire a discharged debt — disk FIRST, the mirror image of [recordDebt]: both keep the debt when the
     * write is refused. Dropping it from memory first would leave the store the only place that still knows,
     * and nothing reads it again until the next launch: the retry [retireDischargedDebt] arms would find
     * nothing to retire and the debt would sit on disk for good, rebuilding the vault on every later connect.
     * Call under [syncMutex].
     */
    private fun retireDebt(link: ServerLink) {
        val next = reconcileDebts - link
        debtStore.save(next)
        reconcileDebts = next
    }

    /**
     * Move a reconcile marker written by an older version (0.2.1 and earlier kept it on the saved link, see
     * [SyncConfig.legacyPendingReconcile]) into [debtStore], once, at startup — an upgrade in the middle of
     * an owed rebuild must not drop it.
     *
     * The debt is written before the config so a failure in between only repeats the migration on the next
     * launch; clearing the flag on the config is what stops the marker from being re-imported after the debt
     * is discharged. Best-effort: an unwritable store must not keep the app from starting, and the marker
     * stays on the link for the next attempt.
     */
    private fun migrateLegacyReconcileMarker() {
        val cfg = configStore.load()?.takeIf { it.legacyPendingReconcile } ?: return
        runCatching {
            recordDebt(ServerLink(cfg.serverUrl, cfg.accountId))
            configStore.save(cfg.copy(legacyPendingReconcile = false))
        }
    }

    /**
     * The reactivation reconcile itself: drop the local records BEFORE resetting the cursor and running the
     * first sync, so the following full re-pull rebuilds them from the server snapshot and the subsequent
     * push can't resurrect a record the server purged while this device was revoked.
     *
     * The drop set is EVERY sync-capable type, NOT the currently-enabled ones: the push after the
     * reconciling pull filters by the SERVER's "what syncs" settings (the pull applies them), which can
     * differ from this device's stale local settings. If we gated the clear by the local settings, a type
     * disabled locally but enabled on the server would keep its stale record through the clear and then be
     * pushed once the pull flips the filter on — resurrecting the purged record. Clearing by the maximal
     * (everything-on) filter covers any server settings; only never-synced, device-local types (terminal
     * history) are kept — plus, record by record, the device-local ones the push filter already refuses
     * ([DeviceLocalRecords]): nothing on the server would restore those. The one sync-capable type held
     * back is [RecordType.TEAM_PEER]: a re-pull restores a pin only if the server wants it restored, and
     * a device without its pins seals the next rotation to whatever key the server answers with (#319).
     *
     * Throws whatever the clear throws — a vault locked at this moment ([Vault.clearRecords] needs an
     * unlocked one) leaves the debt standing over an un-cleared vault, which is what [reconcileOwed] reads.
     *
     * Call with [syncMutex] held (kotlinx [Mutex] is not reentrant): both callers — [activateSession] and
     * the redo in [resumeAfterUnlock] — take it themselves, and every [armedFor]/cursor/config write
     * in here shares that lock with the sync cycles.
     */
    private fun reconcileLocked(config: SyncConfig) {
        // Persist the reconcile intent BEFORE mutating the vault: the server clears revocation on the
        // verify that reported `reactivated` and never reports it again, so a crash between here and
        // the first successful sync would otherwise lose the signal and let the stale records push. The
        // debt is usually already recorded ([rememberReactivation]) — a set write, so re-recording it is
        // free; the paths that reach a reconcile without one (a restore driven by an older launch's debt)
        // get it written here.
        // The link is saved first, and only then the debt. Neither guard depends on that order any more —
        // both read [activeLink], published with the session (issue #241) — but the order still costs
        // nothing: the debt is already in memory before its store write, and the reconcile intent lands
        // before the vault is touched either way, which is what a crash in between must not lose.
        val link = ServerLink(config.serverUrl, config.accountId)
        configStore.save(config)
        recordDebt(link)
        val syncCapable = SyncSettings(syncHosts = true, syncSnippets = true)
        // Device-local records are spared one at a time, not by type: they were never pushed, so the
        // re-pull cannot bring them back and clearing them would simply destroy them (issue #174).
        // Verified peer fingerprints are spared by type, and for the opposite reason: the re-pull WOULD
        // bring them back, but only as the server chooses to hand them back. `reactivated` is the
        // server's own flag, so a server that raises it and then answers the pull without the pins has
        // walked this device back to trusting whatever key it publishes next (#319). A stale pin costs a
        // re-confirmation; a missing one costs the confirmation itself.
        val dropped = RecordType.entries.filter { syncCapable.shouldSync(it) && it != RecordType.TEAM_PEER }
        vault.clearRecords(dropped.toSet(), deviceLocal::survivesClear)
        catalogRefresh.invalidateAll()
        syncState.setCursor(link.cursorKey, 0) // reactivation always full-pulls to rebuild from the server
        armedFor = link // only now, and named — see [retireDischargedDebt]
    }

    /**
     * Adopt the account dataKey on the incoming device: fetch the wrap, unwrap it with the master key,
     * and persistently adopt the key into the local vault ([Vault.adoptDataKey] — re-wrap under
     * [password] + rewrite the file) so records from other devices decrypt across restarts, without
     * re-login. If the wrap doesn't unwrap (different password) — keep the local key. adoptDataKey
     * wipes [password] and consumes [accountDataKey]. Returns `true` if the key was adopted (changed) —
     * the caller forces a full re-pull on that.
     *
     * Whether this changes the vault UNLOCK password is decided by the caller ([doConnect]) via
     * `matchesVault`, not here: re-wrapping under a [password] equal to the current one keeps the unlock
     * password; a different one (only reached after the user confirmed, issue #28) changes it.
     */
    private suspend fun adoptAccountDataKey(syncClient: SyncClient, s: SyncSession, masterKey: MasterKey, password: CharArray): KeyAdoption {
        val wrapped = syncClient.fetchWrappedDataKey(s)
        val accountDataKey = crypto.unwrapDataKey(masterKey, wrapped)
        if (accountDataKey == null) {
            password.fill(' ')
            return KeyAdoption.Undecryptable
        }
        // Key changed → biometrics is wrapped under the old key and would yield the wrong dataKey on
        // fingerprint unlock: ask the platform to reset it (runCatching — a biometrics failure must not
        // fail the connection). If biometrics was enabled, raise the flag so the UI prompts to
        // re-enroll under the new key.
        val adopted = vault.adoptDataKey(accountDataKey, password)
        if (adopted) {
            catalogRefresh.invalidateAll()
            if (runCatching { onDataKeyAdopted() }.getOrDefault(false)) _biometricResetNeeded.value = true
        }
        return if (adopted) KeyAdoption.Adopted else KeyAdoption.AlreadyOurs
    }

    /** Clear the re-enroll prompt (the user re-enrolled or dismissed it). */
    fun acknowledgeBiometricReset() {
        _biometricResetNeeded.value = false
    }

    /** Outcome of [adoptAccountDataKey]: the account key replaced ours, already was ours, or didn't open. */
    private enum class KeyAdoption { Adopted, AlreadyOurs, Undecryptable }

    /**
     * Confirm replacing this device's vault unlock password with the sync password (status
     * [SyncStatus.NeedsPasswordReplaceConfirm]): re-run the paused connect, this time allowed to adopt the
     * differing account key. The password kept from the paused connect is handed to the re-run and wiped in
     * its finally. No-op if nothing is pending (stale tap / already resolved).
     */
    fun confirmPasswordReplace() {
        val pending = pendingReplace ?: return
        pendingReplace = null
        val linking = beginLinking() // the re-run is the same user action as the connect it resumes
        _status.value = SyncStatus.Busy
        scope.launch {
            try {
                opMutex.withLock {
                    doConnect(pending.serverUrl, pending.accountId, pending.password, pending.keepConnected, allowPasswordReplace = true, linking = linking)
                }
            } finally {
                // see [connect]: the re-run cancelled while queued never reaches [doConnect]'s wipe, and
                // the stash it was handed is by then the only reference left to that password.
                pending.password.fill(' ') // idempotent with [doConnect]'s own wipe on the normal path
                endLinking(linking)
            }
        }
    }

    /**
     * Decline replacing the vault unlock password (status [SyncStatus.NeedsPasswordReplaceConfirm]): wipe the
     * kept password and return to the prior state (Configured if a link is saved, else Disabled). The account
     * is untouched and the local vault keeps its current password. No-op if nothing is pending.
     *
     * What the decline does NOT undo is a reactivation the verify login reported ([reconcileDebts]):
     * the server cleared the revocation on that login and won't mention it again, so this device still owes
     * that account a rebuild whenever it does connect. Declining is an answer about the password, not about
     * the revocation.
     */
    fun cancelPasswordReplace() = synchronized(pendingLock) {
        if (pendingReplace == null) return
        clearPendingReplace()
        _status.value = configStore.load()?.let { SyncStatus.Configured(it.serverUrl, it.accountId) } ?: SyncStatus.Disabled
    }

    /**
     * Change the account (sync) password — the single source of truth shared by all devices (issue
     * #32). Atomically on the server: the SRP verifier and the wrapped account dataKey are swapped to
     * the new password's, and every other device is revoked (they re-authenticate with the new
     * password). Locally the vault is re-wrapped under the new password so this device keeps
     * unlocking; the dataKey is unchanged (only its wrap), so biometrics — which wraps the dataKey —
     * stays valid and needs no reset.
     *
     * Server-first ordering is the atomic commit point: if this device dies after the server rotates
     * but before the local re-wrap ([AccountPasswordChange.LocalRewrapFailed]), the account is on the
     * new password and this device heals on its next reconnect via the confirmed-replace path (#28).
     *
     * Requires sync configured ([isConfigured]) and an unlocked vault. Owns copies of [current]/[next]
     * and wipes them (and all derived key material) before returning.
     */
    suspend fun changeAccountPassword(current: CharArray, next: CharArray): AccountPasswordChange {
        val cfg = savedConfig
        if (cfg == null) {
            current.fill(' '); next.fill(' ')
            return AccountPasswordChange.NotConfigured
        }
        // Under opMutex like connect: activating the fresh session must not race with a disconnect or
        // a concurrent connect.
        return try {
            opMutex.withLock {
                // The link above was read before this coroutine queued for the lock, and a connect or a
                // disconnect can hold it for a whole round trip. Run against that stale copy, the
                // rotation would change the password of an account this device has since LEFT, and its
                // activation would save that link back over the live session's — moving the device to a
                // server the user just left. Re-read and only run if it is still the same link; the
                // fresh copy is also the one to work from (it may carry a re-sealed token).
                val fresh = configStore.load()
                if (fresh == null || ServerLink(fresh.serverUrl, fresh.accountId) != ServerLink(cfg.serverUrl, cfg.accountId)) {
                    AccountPasswordChange.LinkMoved
                } else {
                    doChangeAccountPassword(fresh, current, next)
                }
            }
        } finally {
            // If cancelled while waiting for opMutex (dialog dismissed mid-submit), doChangeAccountPassword
            // never ran and never wiped these — wipe here too. Idempotent on the normal path (it already
            // filled them with spaces).
            current.fill(' '); next.fill(' ')
        }
    }

    // Under [opMutex] (see changeAccountPassword).
    private suspend fun doChangeAccountPassword(cfg: SyncConfig, current: CharArray, next: CharArray): AccountPasswordChange {
        // Local current-password check first: catch a typo without a round-trip (and the vault must be
        // unlocked to export the dataKey for the new wrap anyway).
        if (!vault.verifyPassword(current.copyOf())) {
            current.fill(' '); next.fill(' ')
            return AccountPasswordChange.WrongCurrentPassword
        }
        val dataKey = vault.exportDataKey()
        if (dataKey == null) {
            current.fill(' '); next.fill(' ')
            return AccountPasswordChange.Failed(SyncFailureReason.VaultLocked)
        }
        var curMasterKey: MasterKey? = null
        var newMasterKey: MasterKey? = null
        var curAuthKey: ByteArray? = null
        var newAuthKey: ByteArray? = null
        // A client we opened but haven't handed to [activateSession] yet. This one publishes no status
        // of its own — its result reaches the caller only after the `finally` — so it needs the release,
        // not the ordering ([AttemptClient]).
        val attempt = AttemptClient()
        try {
            val syncSalt = crypto.deriveSyncSalt(cfg.accountId)
            val cmk = crypto.deriveMasterKey(current, syncSalt).also { curMasterKey = it }
            val cak = crypto.deriveAuthKey(cmk).also { curAuthKey = it }
            val nmk = crypto.deriveMasterKey(next, syncSalt).also { newMasterKey = it }
            val nak = crypto.deriveAuthKey(nmk).also { newAuthKey = it }
            val newWrapped = crypto.wrapDataKey(nmk, dataKey)
            val device = DeviceInfo(cfg.deviceId, deviceName, platformName)
            val syncClient = attempt.opened(clientFactory(cfg.serverUrl))

            // keep-connected: drop the auto-restore token for the rotation window. If this device dies
            // after the server commits but before the local re-wrap, [restoreSession] must NOT silently
            // bring it back Online under the OLD password on the next launch (the account moved to the
            // new one — issue #32 divergence, and the leaked old password would keep unlocking it). The
            // new token is re-sealed on success; the old one is restored only on errors that provably
            // precede the server commit.
            val hadAutoRestore = cfg.keepConnected && cfg.sealedRefreshToken != null
            if (hadAutoRestore) configStore.save(cfg.copy(sealedRefreshToken = null))

            val newSession = try {
                syncClient.changePassword(cfg.accountId, cak, nak, newWrapped, device)
            } catch (e: SyncException) {
                // UNAUTHORIZED/NOT_FOUND come from the SRP verify gate, and TOO_MANY_REQUESTS from the
                // rate limiter ahead of the route — all three land before any DB write, so nothing
                // rotated and it's safe to restore the auto-restore token (a wrong-password typo or a
                // throttled retry mustn't cost the user their "keep connected"). NETWORK/PROTOCOL/5xx
                // are ambiguous (the server may have committed): leave it cleared and let the user
                // reconnect with the new password.
                val rejectedBeforeAnyWrite = e.kind == SyncException.Kind.UNAUTHORIZED ||
                    e.kind == SyncException.Kind.NOT_FOUND ||
                    e.kind == SyncException.Kind.TOO_MANY_REQUESTS
                if (hadAutoRestore && rejectedBeforeAnyWrite) {
                    configStore.save(cfg)
                }
                return when (e.kind) {
                    // A wrong current password (the server's SRP proof failed) or missing account.
                    SyncException.Kind.UNAUTHORIZED, SyncException.Kind.NOT_FOUND ->
                        AccountPasswordChange.Failed(SyncFailureReason.Unauthorized)
                    SyncException.Kind.NETWORK -> AccountPasswordChange.Failed(SyncFailureReason.Network, e.message)
                    SyncException.Kind.RECORD_TOO_LARGE -> AccountPasswordChange.Failed(SyncFailureReason.RecordTooLarge, e.message)
                    SyncException.Kind.PROTOCOL -> AccountPasswordChange.Failed(syncFailure(e).reason, e.message)
                    SyncException.Kind.FORBIDDEN -> AccountPasswordChange.Failed(SyncFailureReason.Rejected, e.message)
                    SyncException.Kind.TOO_MANY_REQUESTS -> AccountPasswordChange.Failed(SyncFailureReason.TooManyRequests)
                    SyncException.Kind.SERVER_ERROR -> AccountPasswordChange.Failed(SyncFailureReason.ServerError, e.message)
                    else -> AccountPasswordChange.Failed(SyncFailureReason.ConnectFailed, e.message)
                }
            }

            // Server rotated. Re-wrap the LOCAL vault under the new password so this device keeps
            // unlocking with it. The dataKey is unchanged, so this doesn't touch biometrics.
            if (!vault.changePassword(current.copyOf(), next.copyOf())) {
                // The account is on the new password but the local re-wrap failed (disk error). Don't
                // report success: this device must reconnect with the new password, and the #28
                // confirmed-replace path re-wraps the local vault then.
                return AccountPasswordChange.LocalRewrapFailed
            }

            // keep-connected: re-seal the fresh refresh token under the (unchanged) dataKey.
            val sealed = if (cfg.keepConnected) {
                vault.exportDataKey()?.let { dk -> try { tokens.seal(dk, newSession.refreshToken) } finally { dk.zeroize() } }
            } else null
            attempt.handedOver() // activateSession closes any superseded client
            activateSession(syncClient, newSession, cfg.copy(sealedRefreshToken = sealed), resetCursor = false)
            return AccountPasswordChange.Success
        } catch (e: CancellationException) {
            throw e // don't swallow cancellation — it would break structured concurrency
        } catch (e: Exception) {
            return AccountPasswordChange.Failed(SyncFailureReason.ConnectFailed, e.message)
        } finally {
            current.fill(' '); next.fill(' ')
            curMasterKey?.zeroize(); newMasterKey?.zeroize()
            curAuthKey?.fill(0); newAuthKey?.fill(0)
            dataKey.zeroize()
            attempt.release() // opened but not activated (error/rewrap-failed path)
        }
    }

    /**
     * Start quick pairing on the logged-in device (variant B): generate a one-time transferKey, seal
     * the live dataKey with it, and hand the envelope to the server ([SyncClient.startPairing]); return
     * a [PairingOffer] — the QR/code string ([PairingPayload]) and expiry. The transferKey travels only
     * in the QR, only the envelope goes to the server, so the server ciphertext is useless without the
     * QR. Requires an active session and unlocked vault; `null` on failure (status → [SyncStatus.Failed]),
     * and always `null` while [pairingRequiresPassword] — then the overload taking the password is the way in.
     * suspend — called from a UI coroutine (short POST); transferKey/dataKey copy are wiped in finally.
     */
    suspend fun startPairing(): PairingOffer? = if (pairingNeedsPassword()) null else openPairing()

    /** Whether [startPairing] refuses and the code takes the master password ([startPairing] with it). */
    val pairingRequiresPassword: Boolean get() = pairingNeedsPassword()

    /** [startPairing] behind the master password, checked on the KDF dispatcher. [password] is wiped. */
    suspend fun startPairing(password: CharArray): PairingStart {
        val verified = try {
            withContext(Dispatchers.Default) { vault.verifyPassword(password) }
        } finally {
            password.fill('\u0000')
        }
        if (!verified) return PairingStart.WrongPassword
        return openPairing()?.let { PairingStart.Offered(it) } ?: PairingStart.Failed
    }

    private suspend fun openPairing(): PairingOffer? {
        val (c, s) = liveSession()?.let { it.client to it.session } ?: return null
        val cfg = configStore.load() ?: return null
        // tryLock serializes pairing: a repeat call before the previous one finishes returns null.
        if (!pairMutex.tryLock()) return null
        // Don't touch global _status: pairing starts when the device is already Online, and a one-off
        // POST failure must not drop the status to Failed (that would collapse the whole Online section
        // along with the pairing card itself). Signal errors only via a null return — the UI shows them locally.
        val dataKey = vault.exportDataKey()
        if (dataKey == null) {
            pairMutex.unlock()
            return null
        }
        val transferKey = crypto.newTransferKey()
        return try {
            val envelope = crypto.sealDataKeyForTransfer(dataKey, transferKey)
            val ticket = c.startPairing(s, envelope)
            // encode() copies transferKey into a base64 string before finally, where the raw array is wiped.
            PairingOffer(PairingPayload(cfg.serverUrl, ticket.code, transferKey).encode(), ticket.expiresAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } finally {
            dataKey.zeroize()
            transferKey.fill(0)
            pairMutex.unlock()
        }
    }

    /**
     * Complete quick pairing on the new device (variant B): take the string from QR/manual entry,
     * claim the session by code ([SyncClient.claimPairing]), unwrap the account dataKey with the
     * transferKey (bypassing the server), and write the local vault under [localPassword] — this
     * password unlocks the device thereafter, no account master password needed. If the vault doesn't
     * exist yet (onboarding join), create it with this password; if it exists but is locked, unlock it.
     * Fire-and-forget launch, progress/result via [status]; activation tail shared with [doConnect]
     * ([activateSession]).
     */
    fun claimPairing(payload: String, localPassword: CharArray, keepConnected: Boolean = false) {
        // Guard against a double launch — as in [connect] (a double submit would leak a Ktor client).
        if (linkingInFlight) {
            localPassword.fill(' ')
            return
        }
        val linking = beginLinking()
        // Busy synchronously (like connect): the onboarding form disables "Skip"/double-submit on Busy.
        _status.value = SyncStatus.Busy
        // Copy and wipe the original before launch (TOCTOU): the coroutine doesn't start immediately, and
        // the caller could wipe the array before vault.create/unlock reads it. The copy is owned by doClaimPairing.
        val owned = localPassword.copyOf()
        localPassword.fill(' ')
        // A fresh linking attempt supersedes any pending vault-password-replace confirmation, exactly as in
        // [connect]: leaving it stashed keeps a password copy in memory for an answer that can no longer be
        // given (the dialog is gone), and its pause stands the keep-connected restore down for as long.
        clearPendingReplace()
        scope.launch {
            try {
                opMutex.withLock { doClaimPairing(payload, owned, keepConnected, linking = linking) }
            } finally {
                owned.fill(' ') // see [connect]: the claim cancelled while queued never reaches the wipe
                endLinking(linking)
            }
        }
    }

    // Under [opMutex] (see claimPairing): session activation must not race with disconnect.
    // [linking]: as in [doConnect] — the operation whose guard [activateSession] releases.
    private suspend fun doClaimPairing(payload: String, localPassword: CharArray, keepConnected: Boolean, linking: Int? = null) {
        _status.value = SyncStatus.Busy
        val parsed = PairingPayload.decode(payload)
        if (parsed == null) {
            localPassword.fill(' ')
            reportLinkingResult(SyncStatus.Failed(SyncFailureReason.PairingCodeMalformed), linking)
            return
        }
        // Keep the unwrapped account key in an outer var to wipe in finally until adoptDataKey takes
        // ownership (null the ref after a successful adopt — else we'd wipe the live key).
        var accountDataKey: DataKey? = null
        // The client this claim opens, released before every status it publishes ([AttemptClient]).
        val attempt = AttemptClient(linking)
        try {
            val syncClient = attempt.opened(clientFactory(parsed.serverUrl))
            val deviceId = deviceIdProvider() // a new device for the account — always a fresh id
            val device = DeviceInfo(deviceId, deviceName, platformName)
            val result = syncClient.claimPairing(parsed.code, device)
            // The one value in the answer this device did not already know, and the server chooses it. It
            // goes into the config, into the account key derivation and into every per-link store key that
            // is rewritten on each cycle — so it is bounded here, at the boundary, to what the server
            // itself accepts at registration. Refused rather than truncated: an id is looked up whole.
            //
            // Same reason as the unopenable envelope below, and for the same reason: the claim has already
            // burned the one-time code, so the only way forward is a fresh one. A generic protocol error
            // would read as "try again", and trying again cannot work.
            if (result.accountId.isEmpty() || result.accountId.length > MAX_ACCOUNT_ID_CHARS) {
                attempt.report(SyncStatus.Failed(SyncFailureReason.PairingCodeInvalid))
                return
            }

            val decoded = crypto.openTransferredDataKey(parsed.transferKey, result.encryptedDataKey)
            if (decoded == null) {
                // transferKey didn't fit the envelope — a corrupt/tampered code. claimPairing already
                // burned the one-time code on the server; a retry won't help: have the user re-pair.
                attempt.report(SyncStatus.Failed(SyncFailureReason.PairingCodeInvalid))
                return
            }
            accountDataKey = decoded

            // Bring the local vault to an unlocked state under [localPassword], then adopt the account
            // key (re-wrap under this password + rewrite the file). Existing local records under the old
            // key become unreadable — synced ones return via the full re-pull below.
            if (!vault.exists()) {
                vault.create(localPassword.copyOf())
            } else if (!vault.isUnlocked) {
                when (vault.unlock(localPassword.copyOf())) {
                    UnlockResult.Success -> {}
                    UnlockResult.WrongPassword -> {
                        attempt.report(SyncStatus.Failed(SyncFailureReason.WrongDevicePassword))
                        return
                    }
                    UnlockResult.Corrupted -> {
                        attempt.report(SyncStatus.Failed(SyncFailureReason.LocalVaultCorrupted))
                        return
                    }
                }
            }
            val adopted = vault.adoptDataKey(decoded, localPassword.copyOf())
            // adoptDataKey takes ownership of the key only when adopted (true). If it rejected the key
            // (false — matched the current one; practically impossible for a new device) — ownership
            // stays with us, keep the ref so finally wipes it. Otherwise null it.
            if (adopted) {
                accountDataKey = null
                catalogRefresh.invalidateAll()
            }
            if (adopted && runCatching { onDataKeyAdopted() }.getOrDefault(false)) {
                _biometricResetNeeded.value = true
            }

            val sealed = if (keepConnected) {
                vault.exportDataKey()?.let { dk -> try { tokens.seal(dk, result.session.refreshToken) } finally { dk.zeroize() } }
            } else null
            // Client ownership passes to the [client] field on the first activation assignment.
            attempt.handedOver()
            // New device: no local records — full re-pull of the account's whole history
            // (resetCursor, like adoptedKey in doConnect).
            activateSession(
                syncClient,
                result.session,
                SyncConfig(parsed.serverUrl, result.accountId, deviceId, keepConnected, sealed),
                resetCursor = true,
                linking = linking,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            attempt.report(syncFailure(e))
        } catch (e: Exception) {
            // No e.message: it can leak crypto/Ktor internals to the UI.
            attempt.report(SyncStatus.Failed(SyncFailureReason.PairingFailed))
        } finally {
            localPassword.fill(' ')
            accountDataKey?.zeroize() // if adopt wasn't reached (or the key was rejected) — wipe the unwrapped key
            parsed.transferKey.fill(0)
            attempt.release() // the backstop for a path that neither reported nor handed over
        }
    }

    /**
     * Reread "what to sync" from the vault into [syncSettings]. On a locked vault the store returns
     * default. Called automatically after a sync that pulled, and manually when showing the settings
     * screen (after unlock the vault value is available, whereas the flow may have started at default on
     * a locked start). Vault read (disk + AEAD) is moved off the UI thread to [scope] — ANR risk.
     */
    fun refreshSyncSettings() {
        scope.launch { _syncSettings.value = settingsStore.load() }
    }

    /**
     * Save "what to sync" (account level). [syncSettings] is updated immediately (optimistically, for a
     * responsive toggle); the vault write runs on [scope] (disk/atomicWrite off the UI thread). Settings
     * are a normal vault record, so [Vault.put] emits localChanges and live-push sends it to the server
     * (and from there to other devices).
     *
     * Re-enable backfill: when enabling a previously disabled type, reset the cursor to 0 before saving —
     * while the type was OFF the cursor passed the serverSeq of others' records of that type, and without
     * a reset re-enabling wouldn't pull them. The full re-pull is idempotent ([Vault.mergeRemote] by LWW),
     * so extra duplicates are harmless.
     */
    fun setSyncSettings(settings: SyncSettings) {
        val previous = _syncSettings.value
        _syncSettings.value = settings
        scope.launch {
            try {
                val reEnabled = (settings.syncHosts && !previous.syncHosts) ||
                    (settings.syncSnippets && !previous.syncSnippets)
                // Reset and save under the lock every cycle holds for its whole duration, and both of them
                // inside it. Neither half is enough alone: an unlocked reset is overwritten by the tip a
                // running cycle writes when it finishes, and a cycle that slips in between the reset and
                // the save pulls from 0 while the engine still reads the OLD filter — it drops every record
                // of the type just re-enabled and writes the tip back over the reset. Either way the
                // backfill this exists for never happens, silently, under an Online status.
                //
                // save after the cursor reset: its localChanges wakes pushJob→runSync, which must see the
                // already-reset cursor and do a full re-pull.
                syncMutex.withLock {
                    if (reEnabled) cursorKey()?.let { syncState.setCursor(it, 0) }
                    settingsStore.save(settings)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // vault save failed (vault locked, disk full) — otherwise the error would go silently to
                // the SupervisorJob and the optimistically-toggled switch would "snap back" on the next
                // refreshSyncSettings without explanation. Roll the UI back to previous and signal.
                _syncSettings.value = previous
                _status.value = SyncStatus.Failed(SyncFailureReason.SaveSettingsFailed, e.message)
            }
        }
    }

    /**
     * Recovery full re-pull: reset the account cursor to 0 and run a cycle — the server returns all
     * records again, merge (LWW) is idempotent. Needed when a record is irrecoverably lost to delta
     * sync: an old client that didn't know a type (e.g. TEAM before Teams existed) silently skipped it
     * while advancing the cursor, and other devices' re-pushes don't raise seq, so the delta never
     * brings it again. No-op if not connected.
     */
    fun recoverFullPull() {
        if (session == null || client == null) return
        scope.launch {
            // Under the lock every cycle holds for its whole duration — so no cycle can be in flight while
            // the reset happens, and any cycle that takes the lock after it does the full pull the reset
            // asked for. An unlocked reset is overwritten by the tip a running cycle writes when it
            // finishes, and the caller (a team whose key never arrived) asks exactly once per process, so
            // a lost reset is never retried and the record stays missing until the app restarts.
            // The reset is a file write and can fail (a full config dir). The caller used to run it on its
            // own thread, where its `op {}` reported the failure; from a launch on a SupervisorJob with no
            // handler it would instead reach the platform's uncaught handler — which on Android kills the
            // app for a recovery the user did not even ask for by name.
            val reset = syncMutex.withLock {
                val key = activeLink?.cursorKey ?: return@withLock false
                try {
                    syncState.setCursor(key, 0)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Reported from inside the lock: outside it, a cycle queued behind this one finishes
                    // Online first and the failure lands on top of a session that is syncing fine.
                    _status.value = SyncStatus.Failed(SyncFailureReason.SyncFailed, e.message)
                    false
                }
            }
            if (reset) syncNow()
        }
    }

    /** Run one sync cycle (pull/merge/push). No-op if not connected. */
    fun syncNow() {
        if (client == null || session == null) return
        scope.launch {
            syncMutex.withLock {
                // Busy only under the mutex and after the client check: setting the status before
                // acquiring the lock let a disconnect slip into that gap and leave runSync's early
                // return without writing status — an eternal Busy spinner.
                val c = client ?: return@withLock
                val s = session ?: return@withLock
                _status.value = SyncStatus.Busy
                runSyncLocked(c, s)
            }
        }
    }

    // Under [syncMutex]: parallel calls (watchJob/pushJob/syncNow/connect) are serialized so cursor and
    // status don't race. withLock is a cancellation point, so a cancel from disconnect/reconnect
    // releases the lock cleanly (CancellationException propagates).
    private suspend fun runSync() = syncMutex.withLock {
        val c = client ?: return@withLock
        val s = session ?: return@withLock
        runSyncLocked(c, s)
    }

    // Body of one sync cycle; called only with [syncMutex] already held (runSync/syncNow).
    private suspend fun runSyncLocked(c: SyncClient, s: SyncSession) {
        // The vault may have locked while this cycle waited for [syncMutex]: the retry loop and the
        // reachability trigger aren't part of [pauseForLock]'s cancel+join ordering (watch/push are),
        // so their runSync can win the mutex after the pause parked Configured. Don't run a cycle
        // that's guaranteed to throw inside the locked vault.
        if (lockPaused) {
            parkOnConfigured()
            return
        }
        // This device owes a reconcile it never performed (see [reconcileOwed]): its vault still holds
        // the records the server purged while it was revoked, and pushing them is exactly the
        // resurrection the debt exists to prevent — silently, under an Online status. Refuse the cycle
        // and name the reason: nothing but a connect/restore/unlock redoes the reconcile, so the user has
        // to act, and a bare Configured would render as "vault locked" over a vault that is open. The session stays
        // published (tearing it down needs [opMutex], which nests outside this lock) but is inert —
        // every cycle lands here until the reconcile actually runs.
        if (reconcileOwed(s.accountId)) {
            _status.value = SyncStatus.Failed(SyncFailureReason.ReconcileRequired)
            return
        }
        try {
            runSyncAttempt(c, s)
        } catch (e: CancellationException) {
            throw e // don't swallow cancellation — it would break structured concurrency
        } catch (e: SyncException) {
            // 401 mid-session = the short-TTL access token expired (15 min by default) while the
            // session stayed alive — the norm on mobile, where the process survives in background far
            // past the TTL. The refresh token in [session] is still valid: rotate and retry once
            // instead of surfacing Failed(Unauthorized), which the UI renders as "logged out".
            if (e.kind == SyncException.Kind.UNAUTHORIZED) {
                // The vault locked while this sync was in flight (pauseForLock doesn't track a manual
                // syncNow, only the subscriptions): don't recover into a state the pause just parked —
                // the retry would throw inside the locked vault and overwrite Configured with a failure.
                if (lockPaused) {
                    configStore.load()?.let { _status.value = SyncStatus.Configured(it.serverUrl, it.accountId) }
                    return
                }
                when (val r = refreshSessionLocked(c, s)) {
                    RefreshResult.Refreshed -> {
                        val fresh = session ?: return
                        try {
                            runSyncAttempt(c, fresh)
                        } catch (e2: CancellationException) {
                            throw e2
                        } catch (e2: SyncException) {
                            _status.value = syncFailure(e2)
                        } catch (e2: Exception) {
                            _status.value = SyncStatus.Failed(SyncFailureReason.SyncFailed, e2.message)
                        }
                    }
                    // Refresh itself was rejected: refreshSessionLocked already tore the dead session
                    // down and parked the status on Configured (password reauth).
                    RefreshResult.Dead -> {}
                    // Session vanished or was replaced (disconnect/connect raced): its owner drives the
                    // status, and retrying the NEW session over the OLD client would send its bearer
                    // token to a possibly different server.
                    RefreshResult.StandDown -> {}
                    // The refresh attempt failed for a non-auth reason: report THAT cause, not the
                    // original 401 — "Unauthorized" for a network blip during refresh would be exactly
                    // the bogus "logged out" rendering this recovery exists to remove. The session
                    // stays; the next sync retries the whole recovery.
                    is RefreshResult.Failed ->
                        _status.value = (r.cause as? SyncException)?.let { syncFailure(it) }
                            ?: SyncStatus.Failed(SyncFailureReason.SyncFailed, r.cause.message)
                }
            } else {
                _status.value = syncFailure(e)
            }
        } catch (e: Exception) {
            // Unexpected (serialization, OOM, engine bug) — otherwise it would go silently to the
            // SupervisorJob and the status stuck on Busy (eternal spinner). syncNow/restoreSession call this.
            _status.value = SyncStatus.Failed(SyncFailureReason.SyncFailed, e.message)
        }
        // The vault locked while this cycle was in flight (pauseForLock joins only watch/push, so an
        // untracked cycle — retry tick, syncNow, reachability trigger — can still be running when it
        // parks Configured): whatever this cycle just wrote is stale. Restore Configured instead of
        // leaving a Failed that nothing behind the lock screen would ever correct. Mirrors the
        // lockPaused branch of the 401 recovery above, which covers only the UNAUTHORIZED path.
        if (lockPaused) {
            parkOnConfigured()
            return
        }
        // A network failure is transient by nature — retry with backoff instead of leaving the status
        // parked on "Sync error" until a manual sync. One central hook: every sync cycle ends here.
        if ((_status.value as? SyncStatus.Failed)?.reason == SyncFailureReason.Network) scheduleNetworkRetry()
    }

    /** The live session, the client it belongs to and their generation — always read as one. */
    private fun liveSession(): LiveSession? = liveRef

    /**
     * Whether a reactivation reconcile is owed on this account but was never performed here: a debt for the
     * saved link stands ([reconcileDebts]) and this coordinator did not rebuild THAT link ([armedFor]).
     *
     * [activateSession] publishes the session and reconciles in one locked section, so a cycle can no
     * longer slip in mid-reconcile — but the clear itself can throw (an auto-lock landing inside the
     * connect: [Vault.clearRecords] needs an unlocked vault), and the debt is persisted before the
     * vault is touched. That leaves a live session over a vault full of pre-revocation records, as does
     * any activation that doesn't reconcile at all ([doChangeAccountPassword]) while a debt stands.
     * Issue #142.
     *
     * A debt whose disk write was refused counts exactly the same — it is the same obligation, held in
     * memory — which is why [reconcileDebts] and not the store is what this reads: otherwise a full disk
     * would leave the guard blind and every cycle would run over the un-rebuilt vault.
     *
     * Read under [syncMutex] like [armedFor] itself, and matched on the link the live session is on — on
     * BOTH sides. A debt owed by this device to another server, or another account, says nothing about this
     * session; neither does a rebuild that ran for another link, and taking one for permission is what let
     * a session sync a vault whose records the server it is talking to had purged (issue #172).
     *
     * The link comes from [activeLink], published with the session itself, and not from the saved config:
     * that write is a separate one and can be refused, which used to leave this guard answering for the
     * link the device came FROM while the session was already on the next one (issue #241).
     */
    private fun reconcileOwed(accountId: String): Boolean {
        val link = activeLink ?: return false
        if (link.accountId != accountId) return false
        if (armedFor == link) return false
        return link in reconcileDebts
    }

    /**
     * Where this device's delta cursor is filed: under the whole link, never the account id alone. Two
     * self-hosted servers under one account id would otherwise share a cursor, and the second one's first
     * pull would start at the first one's tip — every record at or below it never pulled, permanently,
     * under an Online status (issue #242).
     *
     * The live session's link, or the saved one when there is none: a settings toggle resets the cursor
     * with sync merely configured. Null when there is neither — no link, no cursor to touch.
     */
    private fun cursorKey(): String? =
        (activeLink ?: configStore.load()?.let { ServerLink(it.serverUrl, it.accountId) })?.cursorKey

    /** Park the status on Configured (the vault-locked resting state); Disabled without a link. */
    private fun parkOnConfigured() {
        _status.value = configStore.load()?.let { SyncStatus.Configured(it.serverUrl, it.accountId) }
            ?: SyncStatus.Disabled
    }

    /**
     * Retry loop for a sync that failed with [SyncFailureReason.Network]: re-run with exponential
     * backoff ([SYNC_RETRY_MIN_MS]…[SYNC_RETRY_MAX_MS]) until the status stops being that failure.
     * Complements the reachability trigger (init): that one fires only on an UNREACHABLE→REACHABLE
     * transition of the health ping, which never comes for a blip the ping didn't see (transient DNS
     * failure, one dropped connection). Self-terminating — every tick rechecks the pause flag, the
     * session, and the status, so lock/disconnect/success all end it without an explicit cancel; a
     * successful retry sets Online inside [runSync] itself. Scheduled under [syncMutex] (the caller
     * holds it), so the single-instance check doesn't race.
     *
     * Single instance is deliberate: a failure that lands while a loop is already sleeping inherits
     * its current backoff rather than resetting to the minimum — it's the same server, and the
     * reachability trigger reacts to a real recovery instantly regardless of where the backoff is.
     * Session turnover does reset it: activateSession/stopSubscriptions cancel the loop, so a fresh
     * session's first failure re-arms at [SYNC_RETRY_MIN_MS].
     */
    private fun scheduleNetworkRetry() {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            var backoff = SYNC_RETRY_MIN_MS
            while (true) {
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(SYNC_RETRY_MAX_MS)
                if (lockPaused || session == null || client == null) return@launch
                if ((_status.value as? SyncStatus.Failed)?.reason != SyncFailureReason.Network) return@launch
                runSync()
            }
        }
    }

    // One sync attempt + the Online bookkeeping; exceptions propagate to runSyncLocked.
    private suspend fun runSyncAttempt(c: SyncClient, s: SyncSession) {
        val outcome = catalogRefresh.sync { engineFactory(c).sync(s) }
        retireDischargedDebt(s.accountId)
        _status.value = SyncStatus.Online(s.accountId, outcome.pushed, outcome.pulled, outcome.changedTypes)
        if (outcome.rejected > 0) runCatching { onRecordsRejected(outcome.rejected) }
        catalogRefresh.refresh()
    }

    /**
     * Retire the reactivation debt for the saved link once a sync cycle for that link has actually
     * succeeded. [armedFor] names the link this coordinator dropped the local records and reset the cursor
     * for, so a cycle on that same link IS the full re-pull the debt is waiting for — including one reached
     * by a later retry (backoff loop, reachability trigger, manual sync) after the reconcile's own first
     * cycle failed.
     *
     * The debt on its own would be the wrong permission: it is recorded BEFORE the vault is touched (a
     * crash in between must not lose the signal), so a clear that threw — an auto-lock landing inside the
     * connect — leaves it standing over a vault nothing was dropped from, on a session that is already
     * published. Retiring it there would strand the pre-revocation records; that session's cycles are
     * refused ([reconcileOwed]) and the reconcile is redone instead — by the next connect/restore, or by
     * the unlock that hands the clear the vault it needed ([redoOwedReconcileLocked]).
     *
     * Called before the status is published: [SyncStatus.Online] is what every observer reacts to, and
     * retiring the debt afterwards leaves a window in which Online is on screen while the device still
     * owes a rebuild. Matched against [activeLink] — the link published with the live session — and not
     * against a captured copy or the saved config: the debt is keyed on a link, and a connect that ran in
     * between may have moved this coordinator to another one. A cycle on another link retires
     * nothing and ends the arming instead of carrying it: it just pulled that link's records into the
     * vault, so the rebuild the arming stood for no longer describes what is in there (issue #172). The
     * debt it left stands, and the next connect back rebuilds once more — never a record the server purged.
     * Belt and braces on the same rule as [activateSession]'s: for a cycle to reach here on a foreign link
     * it would have to have passed [reconcileOwed], which compares the same two links — so this branch is
     * unreachable today, and "unreachable" is worth a lock when what it guards is a purged record coming
     * back. It is not what makes the arming safe; the link-keyed reads are.
     *
     * Best-effort like [resealRefreshToken]: a store that fails must not turn a sync that succeeded into a
     * failure — [armedFor] stays up so the next cycle retries the write.
     */
    private fun retireDischargedDebt(accountId: String) {
        val armed = armedFor ?: return
        // No live link means no session, and this runs inside one — keep the arming rather than spend it on
        // a state that cannot answer: the debt would otherwise stand with nothing left to retire it.
        val link = activeLink ?: return
        runCatching {
            if (armed.accountId != accountId || link != armed) {
                armedFor = null
                return@runCatching
            }
            if (armed in reconcileDebts) retireDebt(armed)
            // Also when the link owes nothing: there is nothing left for a later cycle to retire.
            armedFor = null
        }
    }

    /** What [refreshSessionLocked] did with the expired session. */
    private sealed interface RefreshResult {
        /** Tokens rotated (or already rotated by the other recovery path): retry the failed call. */
        data object Refreshed : RefreshResult

        /** Refresh token rejected: session torn down, status parked on Configured (password reauth). */
        data object Dead : RefreshResult

        /** Session vanished or was replaced while we ran: its new owner drives status — do nothing. */
        data object StandDown : RefreshResult

        /** The refresh attempt itself failed (network/protocol); session kept for a later retry. */
        data class Failed(val cause: Exception) : RefreshResult
    }

    /**
     * Rotate the tokens of the live session via its refresh token ([SyncClient.refresh]) after a 401.
     * Call with [syncMutex] held — every [session]/config writer shares it: [disconnect]'s null and
     * [activateSession]'s publish take syncMutex too, so a suspended refresh can't clobber a session
     * or config another path just wrote. [stale] is the session the caller failed with; if [session]
     * moved on since (a parallel connect, or the other of the two 401-recovery paths — sync and
     * watch — won the race), nothing is rotated ([RefreshResult.StandDown]). The identity is
     * re-checked after the suspending refresh as defense-in-depth for any future writer that
     * bypasses the mutex.
     *
     * A refresh rejected as UNAUTHORIZED/NOT_FOUND means the refresh token itself is dead (device
     * revoked, 30-day expiry, account gone): tear the session down — cancel the live subscriptions
     * (no join: the watch loop may be this very caller and exits on the nulled session by itself),
     * close the client (disconnect's "no live client" hygiene), drop the known-dead sealed token so
     * cold starts stop burning a refresh round trip on it — and park on [SyncStatus.Configured]: the
     * link survives and the user reconnects with the password, mirroring [restoreSession]'s fallback.
     */
    private suspend fun refreshSessionLocked(c: SyncClient, stale: SyncSession): RefreshResult {
        // The caller's client, not just its session: a caller that started before an activation holds the
        // PREVIOUS server's client, and rotating through it would hand that server the refresh token of
        // the account on the new one. Its call belongs to a session that is gone — stand down (issue #240).
        if (c !== client) return RefreshResult.StandDown
        val current = session ?: return RefreshResult.StandDown
        if (current !== stale) return RefreshResult.Refreshed
        val fresh = try {
            c.refresh(stale)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            if (e.kind == SyncException.Kind.UNAUTHORIZED || e.kind == SyncException.Kind.NOT_FOUND) {
                if (session !== stale) return RefreshResult.StandDown
                return tearDownDeadSessionLocked(c)
            }
            return RefreshResult.Failed(e)
        } catch (e: Exception) {
            return RefreshResult.Failed(e)
        }
        val live = liveRef ?: return RefreshResult.StandDown
        if (live.session !== stale) return RefreshResult.StandDown
        // Same generation: a rotation is the same session with new tokens, and the subscriptions that
        // belong to it must keep running.
        liveRef = LiveSession(live.client, fresh, live.epoch, live.link)
        resealRefreshToken(fresh)
        return RefreshResult.Refreshed
    }

    /**
     * The refresh token itself is dead (device revoked, 30-day expiry, account gone): drop the session and
     * everything that was living off it, forget the known-dead sealed token so cold starts stop burning a
     * round trip on it, and park on [SyncStatus.Configured] — the link survives and the user reconnects
     * with the password. Under [syncMutex], from [refreshSessionLocked] only.
     */
    private suspend fun tearDownDeadSessionLocked(c: SyncClient): RefreshResult {
        liveRef = null
        sessionEpoch += 1
        watchJob?.cancel() // cancel only — join/replace stay under opMutex (activateSession/disconnect)
        pushJob?.cancel()
        retryJob?.cancel() // the session is dead — nothing left for the retry loop to heal
        runCatching { c.close() }
        val cfg = configStore.load()
        if (cfg?.sealedRefreshToken != null) {
            runCatching { configStore.save(cfg.copy(sealedRefreshToken = null)) }
        }
        _status.value = cfg?.let { SyncStatus.Configured(it.serverUrl, it.accountId) } ?: SyncStatus.Disabled
        return RefreshResult.Dead
    }

    /**
     * keep-connected: re-seal the rotated refresh token into the config, or the next cold-start
     * [restoreSession] would run on a stale (eventually 30-day-expired) one. Best-effort: a locked
     * vault or a config write failure must not fail the recovery — the old sealed token stays valid
     * until its own expiry (the server's refresh tokens are stateless, not single-use).
     */
    private fun resealRefreshToken(fresh: SyncSession) {
        val cfg = configStore.load() ?: return
        if (!cfg.keepConnected) return
        val dk = vault.exportDataKey() ?: return
        try {
            runCatching { configStore.save(cfg.copy(sealedRefreshToken = tokens.seal(dk, fresh.refreshToken))) }
        } finally {
            dk.zeroize()
        }
    }

    /**
     * Whether a WS signal with cursor [remoteCursor] should trigger a delta pull. `true` only when the
     * server advanced past our saved cursor (= remote changes appeared). An equal/behind cursor is an
     * echo of our own push with nothing to pull: suppress it to avoid a push→WS→push loop. `internal`
     * (not private) — a hook for the unit test [SyncCoordinatorWatchGuardTest].
     */
    internal fun signalAdvancesCursor(remoteCursor: Long): Boolean =
        remoteCursor > (cursorKey()?.let { syncState.cursor(it) } ?: 0L)

    /**
     * Subscribe to server change notifications (WS `/sync`) and pull the delta on each signal —
     * realtime live-pull instead of a manual "Sync". Cancels the previous subscription (reconnect);
     * cancel/join/replace are atomic w.r.t. [disconnect] — called only under [opMutex]. Best-effort: a
     * WS drop/error doesn't kill live-pull forever — reconnect with exponential backoff
     * ([WATCH_RETRY_MIN_MS]…[WATCH_RETRY_MAX_MS]) until the coroutine is cancelled (disconnect/reconnect).
     * Without this a transient network dip would silently kill live-pull while the status stayed Online.
     * Don't drop the status to Failed — a connectivity blink shouldn't kill a working Online; manual
     * [syncNow] is always available. [runSync] per signal runs sequentially (collect isn't parallel) and
     * doesn't blink Busy.
     */
    private suspend fun startWatch() {
        val c = client ?: return
        if (session == null) return
        // cancel + join the old subscription before starting a new one (reconnect without disconnect):
        // otherwise the old collect could run runSync with the new session under the old cursor.
        watchJob?.cancel()
        watchJob?.join()
        // The generation this subscription belongs to, read under the opMutex the caller holds — the only
        // place a new one can be published from.
        val epoch = sessionEpoch
        watchJob = scope.launch {
            var backoff = WATCH_RETRY_MIN_MS
            while (true) {
                // Re-read the live session on every attempt: a mid-session token rotation (the 401
                // recovery in runSyncLocked, or the refresh below) must reach the next WS handshake —
                // a captured copy would reconnect with the dead access token forever, live-pull
                // silently gone while the status stays Online. A nulled session (dead refresh token,
                // disconnect is a cancel and never reaches here) ends the loop.
                //
                // Under [syncMutex], and paired with the epoch check, because the same re-read is what
                // let this loop pick up a session published for ANOTHER server and open a stream to it
                // with [c] — the client of the server this loop belongs to (issue #240). The publish
                // writes both fields under that lock, so reading them under it can never see one without
                // the other; a session of a newer generation ends the loop instead.
                val s = syncMutex.withLock { session?.takeIf { sessionEpoch == epoch } } ?: break
                try {
                    c.changes(s).collect { signal ->
                        backoff = WATCH_RETRY_MIN_MS // a live signal — reset the delay to the minimum
                        when (signal) {
                            is SyncSignal.Account ->
                                // Pull the delta only if the server advanced past our cursor. Otherwise
                                // our own push, returning as a WS signal with an already-known cursor,
                                // would trigger a redundant sync — the second push→WS→push loop breaker
                                // (defense-in-depth to the server guard).
                                if (signalAdvancesCursor(signal.cursor)) runSync()
                            // Team signals are TeamsCoordinator's job (its own cursor guard is there);
                            // the share directory rides the same channel, since it is team-scoped too.
                            is SyncSignal.Team, is SyncSignal.Shares, SyncSignal.Membership ->
                                onTeamSignal?.invoke(signal)
                        }
                    }
                    // collect finished without an exception = server closed the stream cleanly; reconnect below.
                } catch (e: CancellationException) {
                    throw e // don't swallow cancellation (disconnect/reconnect)
                } catch (e: Exception) {
                    // WS dropped. A handshake 401 (access token expired while the socket was down)
                    // surfaces as an untyped Ktor error, indistinguishable from a network blip — so
                    // rotate the tokens best-effort before retrying. Cheap: rate-limited by the
                    // backoff, a no-op when another path already rotated, and a healthy-token rotate
                    // is harmless (server refresh tokens are stateless, the old one stays valid). A
                    // dead refresh token nulls the session — the re-read above ends the loop.
                    syncMutex.withLock { if (sessionEpoch == epoch) refreshSessionLocked(c, s) }
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(WATCH_RETRY_MAX_MS)
            }
        }
    }

    /**
     * Subscribe to local vault changes and auto-push them (live-sync): an edit/add/delete triggers a
     * sync, no manual "Sync". Debounce [PUSH_DEBOUNCE_MS] coalesces a burst of quick edits (bulk import,
     * rename with autosave) into one sync. Cancels the previous subscription (reconnect); like
     * [startWatch], called only under [opMutex]. [runSync] does pull+push: pull→merge doesn't emit
     * localChanges, so incoming records don't spawn a new push — no loop.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private suspend fun startLocalPush() {
        if (client == null || session == null) return
        pushJob?.cancel()
        pushJob?.join() // like startWatch: wait for the old subscription to stop before starting a new one
        val epoch = sessionEpoch
        pushJob = scope.launch {
            vault.localChanges
                .debounce(PUSH_DEBOUNCE_MS)
                // The epoch, like in [startWatch]: an edit debounced across an activation must not be
                // pushed by the subscription of the session that is gone. The cycle it would start reads
                // the live client and session, so it is the new session's cycle either way — but a
                // superseded job driving one is a job nothing is left to account for.
                .collect { if (sessionEpoch == epoch && client != null && session != null) runSync() }
        }
    }

    suspend fun listDevices(): List<RemoteDevice> {
        val (c, s) = liveSession()?.let { it.client to it.session } ?: return emptyList()
        // Not runCatching: it would swallow CancellationException and break structured concurrency.
        return try {
            c.listDevices(s)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * The server's own view of this account — device count, stored ciphertext, instance version — for
     * the Teams screen's Server card. Null without a session or when the call fails: the card then
     * shows what it knows (the endpoint) and dashes for the rest, which is what an unreachable server
     * actually means.
     */
    suspend fun serverSummary(): AccountSummary? {
        val (c, s) = liveSession()?.let { it.client to it.session } ?: return null
        return try {
            c.accountSummary(s)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Revoke another device by [deviceId] (Settings → Account). No-op without an active session.
     * Returns `true` if the server confirmed the revoke — the UI rereads the device list on that. The
     * UI doesn't offer revoking the current device (that's [disconnect]).
     */
    suspend fun revokeDevice(deviceId: String): Boolean {
        val (c, s) = liveSession()?.let { it.client to it.session } ?: return false
        return try {
            c.revokeDevice(s, deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Revoke is a security action (reaction to a lost device): a silent false is indistinguishable
            // in the UI from "no such device", so the user doesn't know if it revoked. Signal the error via
            // status so the Sync section shows the failure, and return false (list isn't reread).
            _status.value = SyncStatus.Failed(SyncFailureReason.RevokeFailed, e.message)
            false
        }
    }

    /**
     * Whether the account currently has a web password (Settings → Sync → Web access), or `null`
     * when it can't be told: no session, a server too old to answer, or the request failed. `null`
     * is not `false` — the card must not report "web access is off" for an account that has it on.
     */
    suspend fun webAccessEnabled(): Boolean? = try {
        onWebAccess { c, s -> c.webAccessEnabled(s) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Every failure collapses into "can't tell": the card renders it as unknown and still
        // offers to set a password, which is the one action that works from an unknown state.
        null
    }

    /**
     * Set or rotate the web password — the credential that opens the browser account zone, and the
     * only one that ever does. Not the master password: the server serving that page is the server
     * the master password protects, so it never travels there.
     *
     * Owns [password] and wipes it before returning.
     */
    suspend fun setWebPassword(password: CharArray): WebAccessChange = try {
        webAccessChange { c, s -> c.setWebPassword(s, password) }
    } finally {
        // Wiped here rather than in the client: the wire needs an immutable String, so the array is
        // the only copy this side can actually clear. Also covers the cancelled-mid-submit path.
        password.fill(' ')
    }

    /**
     * Remove web access. The server closes the browser session in the same transaction, so this is
     * both "no more sign-ins" and "the one signed in now is out".
     */
    suspend fun clearWebPassword(): WebAccessChange = webAccessChange { c, s -> c.clearWebPassword(s) }

    /** [op] against the web-access endpoints, its failures turned into a [WebAccessChange]. */
    private suspend fun webAccessChange(op: suspend (WebAccessClient, SyncSession) -> Unit): WebAccessChange = try {
        onWebAccess(op)?.let { WebAccessChange.Success } ?: WebAccessChange.NotConnected
    } catch (e: CancellationException) {
        throw e
    } catch (e: SyncException) {
        val failure = syncFailure(e)
        WebAccessChange.Failed(failure.reason, failure.detail)
    } catch (e: Exception) {
        WebAccessChange.Failed(SyncFailureReason.ConnectFailed, e.message)
    }

    /**
     * Runs [op] against the account's web-access endpoints with the live session, or returns `null`
     * when there is none (or the client doesn't speak this protocol — a team-scoped one doesn't).
     *
     * A 401 here is the expired short-TTL access token, not a rejection: the settings screen is
     * typically opened long after the last sync, and the session's refresh token is still good. Same
     * recovery [runSyncLocked] does — rotate once under [syncMutex], retry once — minus its
     * `lockPaused` check: that one exists because a retried *sync* would throw inside the locked
     * vault and overwrite the status, and nothing here reads the vault or writes [status].
     */
    private suspend fun <T> onWebAccess(op: suspend (WebAccessClient, SyncSession) -> T): T? {
        // Client, session and generation in one locked read, and the generation re-checked before the
        // retry: this call outlives an activation (it is a network round trip under no mutex), and the
        // retry used to re-read the live session while still holding the client it started with — one
        // server's client with another server's access token, and the web password in the body (#240).
        val live = liveSession() ?: return null
        val c = live.client
        val web = c as? WebAccessClient ?: return null
        val s = live.session
        return try {
            op(web, s)
        } catch (e: SyncException) {
            if (e.kind != SyncException.Kind.UNAUTHORIZED) throw e
            val refreshed = syncMutex.withLock {
                if (sessionEpoch != live.epoch) RefreshResult.StandDown else refreshSessionLocked(c, s)
            }
            when (refreshed) {
                // The rotated session, read back under the lock and only for this generation.
                RefreshResult.Refreshed ->
                    op(web, syncMutex.withLock { session?.takeIf { sessionEpoch == live.epoch } } ?: throw e)
                // The refresh attempt itself failed (network/protocol): report THAT cause, the way
                // runSyncLocked does. Rethrowing the original 401 would say the session is gone and
                // send the user to re-enter a master password that was never the problem.
                is RefreshResult.Failed -> throw refreshed.cause
                // Dead: the refresh token was rejected and the session is already torn down — the
                // 401 is the truth. StandDown: someone replaced the session under us; this call
                // simply didn't happen, and its own 401 is the honest answer.
                RefreshResult.Dead, RefreshResult.StandDown -> throw e
            }
        }
    }

    /** Disable sync on this device: forget the session and the saved link. */
    fun disconnect() {
        // Under [opMutex]: teardown must not race with activation (connect/claim/restore) — otherwise a
        // disconnect slipping between the network register and publishing client would leave a live Ktor
        // client and a running watch "after disconnect". withLock waits for activation to finish, then
        // tears down its result entirely (invariant: no live client after disconnect).
        scope.launch {
            opMutex.withLock {
                // First cancel both live subscriptions and wait for them to stop, so a finishing runSync
                // can't write Online after the Disabled set below (status stuck on Online, client==null).
                stopSubscriptions()
                // close() and nulling client/session under syncMutex: manual syncNow() launches runSync()
                // and isn't tracked/cancelled anywhere, so without the lock disconnect could close the Ktor
                // client during its own in-flight request. withLock waits for the current runSync; the next
                // one after nulling sees client==null and returns early.
                syncMutex.withLock {
                    // runCatching: a close() failure (I/O at teardown) must not leave the link/cursor in
                    // place — otherwise disconnect would silently fail and the status stick.
                    runCatching { client?.close() }
                    liveRef = null
                    sessionEpoch += 1 // anything still holding the previous generation stands down
                }
                // Forget the sync cursor too: the next connect (to this or another account in the same
                // process) must do a full re-pull, not continue from the last session's tip. runCatching: a
                // cursor write failure (disk full) must not leave configStore/healthTarget/status in a
                // half-detached state ("Disconnect ran but the device is linked again").
                runCatching { cursorKey()?.let { syncState.setCursor(it, 0) } }
                // The recorded debts survive on purpose ([debtStore] is not the config): erasing the link
                // rebuilds nothing, so a debt the reconcile never paid is still owed on the next connect.
                configStore.clear()
                health.setTarget(null) // detached — stop the health ping (poller closes the client, status → UNKNOWN)
                _status.value = SyncStatus.Disabled
            }
        }
    }

    /**
     * Suspend live sync for the duration of a vault lock (from `onBeforeLock`, so it covers the manual
     * lock and both automatic ones): stop the WS live-pull and the local-push subscription. Everything
     * needed to come back — the client, the session, the saved link — is kept, so [resumeAfterUnlock]
     * doesn't ask for a password. This is NOT [disconnect]: that one erases the link.
     *
     * Without it both subscriptions keep running against a vault that can no longer decrypt: every WS
     * signal drives a [runSync] that throws inside the vault, the status parks on Failed, and the WS
     * retry loop keeps reconnecting on a 60s backoff for nothing. The health ping deliberately keeps
     * running (see [ServerHealthMonitor]) — reachability doesn't depend on the vault.
     */
    fun pauseForLock() {
        // Set synchronously, before the launch: [resumeAfterUnlock] clears it, so an unlock that beats
        // this coroutine to opMutex (a long connect holding the lock across lock+unlock) cancels the
        // pause instead of tearing down the session the resume just kept.
        lockPaused = true
        // The lock drops every other decrypted secret ([tearDownForLock]); the password kept for a pending
        // confirmation is the ACCOUNT password, and behind the lock screen nobody can answer the question
        // it belongs to. So the lock declines on the user's behalf — the alternative is that password
        // sitting in the heap for the whole locked period, which is the state the lock exists to prevent.
        //
        // After the flag, not before: a connect still on the network publishes its pause under the same
        // [pendingLock] this reads. Setting the flag first means that publish is either refused (it sees
        // the flag) or already done (and this finds the stash) — never lands in between and survives.
        cancelPasswordReplace()
        // No early return on a null session: a connect in flight holds opMutex and would publish its
        // subscriptions after the lock, with nothing left to stop them. Queueing behind it stops them.
        scope.launch {
            opMutex.withLock {
                if (!lockPaused || session == null) return@withLock
                stopSubscriptions()
                // The link is intact, only the live half is gone: Configured is exactly that state.
                configStore.load()?.let { _status.value = SyncStatus.Configured(it.serverUrl, it.accountId) }
            }
        }
    }

    /**
     * Bring sync back after the vault is unlocked. A session paused by [pauseForLock] is still in
     * memory — resubscribe and pull what was missed; otherwise (cold start) fall back to
     * [restoreSession]. Called from `onVaultUnlocked` on both platforms.
     *
     * An unlock is also the one event that can finish a reconcile this session still owes
     * ([redoOwedReconcileLocked]): the clear that failed needed exactly the unlocked vault the user has
     * just handed us.
     */
    fun resumeAfterUnlock() {
        lockPaused = false
        // The reachability indicator may hold a value from before the device slept (on Android the
        // process freezes with the screen off); don't leave it visibly stale for up to a poll period.
        health.pingNow()
        if (session == null) {
            restoreSession()
            return
        }
        scope.launch {
            opMutex.withLock {
                // A disconnect or a fresh connect may have run while we waited for the mutex; a
                // reconnect has already restarted the subscriptions itself — and it redid the reconcile
                // on its way, which is why the redo below sits behind this guard and not in front of it.
                // isActive, not non-null: an activation that aborts cancels the previous subscriptions
                // in the section that publishes the new session and never reaches the restart, so the
                // field holds a DEAD job — read as "already subscribed", it would leave this session
                // with no live-pull and skip the reconcile redo below for good.
                if (lockPaused || session == null || watchJob?.isActive == true) return@withLock
                // Before the cycle, not after: a reconcile still owed would refuse every cycle below.
                // Lock order holds — syncMutex nests inside the opMutex we're under.
                syncMutex.withLock { redoOwedReconcileLocked() }
                runSync()
                startWatch()
                startLocalPush()
            }
        }
    }

    /**
     * Finish a reactivation reconcile this live session owes ([reconcileOwed]) now that the vault is
     * unlocked. The situation is an auto-lock landing inside a reactivating connect or silent restore: the session was
     * published, [Vault.clearRecords] threw, and the recorded debt stayed standing over an un-cleared vault, so
     * every cycle is refused with [SyncFailureReason.ReconcileRequired]. Only a connect/restore used to
     * redo the reconcile, which asked the user for the master password — for a rebuild that needs none
     * (drop the records, reset the cursor, arm the flag). Issue #147.
     *
     * A reconcile that fails again — the vault re-locked between the unlock and here, or the debt write
     * was refused — is not a new failure: it leaves the debt standing and the session owing the same
     * reconcile, and the cycle right after this call republishes [SyncFailureReason.ReconcileRequired] —
     * the state the user already sees, with the same recovery. Any cause lands there; naming them apart
     * would only rename a stop whose exit is the same.
     *
     * Call under [syncMutex] with [opMutex] held by the caller: it writes [armedFor], the cursor and
     * the config exactly like the activation path does.
     */
    private fun redoOwedReconcileLocked() {
        val accountId = session?.accountId ?: return
        val link = activeLink ?: return
        // Matched on the whole link before anything is dropped: this clear rebuilds the vault for the
        // server the live session is on, and the saved config is a separate write that can name another
        // one (issue #241). Reconciling under it would drop this vault's records against a debt that says
        // nothing about it — and save that foreign link on the way out. ([reconcileOwed] matches the same
        // link; the two agree because nothing suspends in between.)
        val cfg = configStore.load()?.takeIf { ServerLink(it.serverUrl, it.accountId) == link } ?: return
        if (!reconcileOwed(accountId)) return
        // Not swallowed silently: the cycle the caller runs next reads the same debt this clear failed to
        // retire and publishes the refusal, so the failure keeps its own status — see the KDoc above.
        // runCatching is safe here: [reconcileLocked] has no suspension point, so there is no
        // CancellationException for it to absorb.
        runCatching { reconcileLocked(cfg) }
    }

    /**
     * Cancel and await both live subscriptions. cancel() only signals — a collect might be mid-[runSync],
     * and without the join its finishing cycle would write a status after the caller set its own.
     * Under [opMutex] like every other write to these fields.
     */
    private suspend fun stopSubscriptions() {
        watchJob?.cancel()
        pushJob?.cancel()
        // Cancel-only, no join: the retry loop takes only syncMutex and self-checks every tick — the
        // cancel just frees the slot so the next failure arms a fresh loop at the minimum backoff.
        retryJob?.cancel()
        watchJob?.join()
        pushJob?.join()
        watchJob = null
        pushJob = null
        retryJob = null
    }

    /**
     * Silently restore the session after a restart if "keep connected" is on: decrypt the saved refresh
     * token under the dataKey and refresh the session via the server. Call after the vault is unlocked
     * (dataKey needed) — usually from `onVaultUnlocked`. Vault locked / no token → no-op (stays
     * [SyncStatus.Configured]); token expired / no connection → fall back to Configured (link not
     * erased, user reconnects by password). Already connected → no-op.
     *
     * A connect paused on [SyncStatus.NeedsPasswordReplaceConfirm] is a no-op too: that pause owns the
     * status, and a restore writing over it takes the dialog off the screen while the stashed password
     * stays in memory — nothing but that dialog can confirm or decline it (issue #278).
     *
     * The pause defers the restore rather than replacing it: confirming makes a session of its own, which
     * is what this would have restored. Declining deliberately does NOT call this — a restore that owes a
     * reactivation rebuild clears the vault and re-pulls it ([reconcileLocked]), and "no, don't change my
     * password" must not be the button that empties the host list. What releases it afterwards is the next
     * ordinary trigger: a vault unlock, or an UNREACHABLE→REACHABLE edge if the server was down. On a
     * server that never went down neither fires, so a declined device stays on [SyncStatus.Configured]
     * ("reconnect with your password") until the next unlock or app start — visibly offline, not silently.
     */
    fun restoreSession() {
        // Cheap pre-check only — the authoritative copy is re-loaded under the lock below.
        val quick = configStore.load() ?: return
        if (!quick.keepConnected || quick.sealedRefreshToken == null || session != null) return
        if (pendingReplace != null) return
        scope.launch { opMutex.withLock { doRestoreSession() } }
    }

    // Under [opMutex] (see restoreSession): activating the restored session must not race with a
    // disconnect or a concurrent connect.
    private suspend fun doRestoreSession() {
        // Re-load and re-check under the lock: while this coroutine waited for opMutex, a parallel
        // connect/claim may have activated a session (nothing to restore), a disconnect may have erased
        // the link — restoring from the stale pre-check copy would silently re-link a device the user just
        // disconnected (the refresh token is still valid server-side; disconnect doesn't revoke it) — or a
        // connect may have paused on the password-replace confirmation, which owns the status from then on.
        val cfg = configStore.load() ?: return
        if (!cfg.keepConnected || cfg.sealedRefreshToken == null || session != null) return
        if (pendingReplace != null) return
        val dataKey = vault.exportDataKey() ?: return
        _status.value = SyncStatus.Busy
        // As in [doConnect] and [doClaimPairing]: a failing refresh (dead token, 5xx, a server that flaps
        // its health ping) must not strand a Ktor engine, and the fall back to Configured below must not be
        // published while this restore still holds one ([AttemptClient]).
        val attempt = AttemptClient()
        try {
            val refreshToken = tokens.open(dataKey, cfg.sealedRefreshToken)
            if (refreshToken == null) {
                // Nothing is open yet, so the release is a no-op — reported through the attempt anyway,
                // so an edit that ever opens the client above this check cannot reinstate #365 in silence.
                attempt.report(SyncStatus.Configured(cfg.serverUrl, cfg.accountId))
                return
            }
            val syncClient = attempt.opened(clientFactory(cfg.serverUrl))
            val newSession = syncClient.refresh(SyncSession(cfg.accountId, "", refreshToken))
            // A reconcile interrupted before it finished must still run on this silent restore — refresh
            // carries no `reactivated` signal, so a standing debt is the only thing that redoes it before
            // the first push, whether it was recorded by this launch or an earlier one.
            val reconcile = ServerLink(cfg.serverUrl, cfg.accountId) in reconcileDebts
            // refresh rotates the token — re-save it sealed under the dataKey (inside activation). Sealed
            // BEFORE the hand-off below, as in [doChangeAccountPassword]: a throw here with the field
            // already nulled would leave the client open and unowned, which is the leak this tracks.
            val sealed = tokens.seal(dataKey, newSession.refreshToken)
            attempt.handedOver() // activateSession closes any superseded client
            activateSession(
                syncClient,
                newSession,
                cfg.copy(sealedRefreshToken = sealed),
                resetCursor = reconcile,
                clearLocalRecords = reconcile,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Any restore failure (expired token, no connection, other) — fall back to Configured, don't
            // erase the link (reconnect by password). Catch Exception, not just SyncException: otherwise
            // something unexpected would stick on Busy (eternal spinner).
            attempt.report(SyncStatus.Configured(cfg.serverUrl, cfg.accountId))
        } finally {
            dataKey.zeroize() // dataKey copy — wipe it, the live key stays with the vault
            attempt.release() // the backstop for a path that neither reported nor handed over
        }
    }
}

/** [SyncException] → typed [SyncStatus.Failed] (texts in the UI layer). */
internal fun syncFailure(e: SyncException): SyncStatus.Failed = when (e.kind) {
    SyncException.Kind.UNAUTHORIZED -> SyncStatus.Failed(SyncFailureReason.Unauthorized)
    SyncException.Kind.NOT_FOUND -> SyncStatus.Failed(SyncFailureReason.AccountNotFound)
    SyncException.Kind.CONFLICT -> SyncStatus.Failed(SyncFailureReason.AccountExists)
    SyncException.Kind.GONE -> SyncStatus.Failed(SyncFailureReason.PairingCodeExpired)
    SyncException.Kind.NETWORK -> SyncStatus.Failed(SyncFailureReason.Network, e.message)
    SyncException.Kind.RECORD_TOO_LARGE -> SyncStatus.Failed(SyncFailureReason.RecordTooLarge, e.message)
    SyncException.Kind.PROTOCOL -> SyncStatus.Failed(
        if (e.status == 413) SyncFailureReason.RequestTooLarge else SyncFailureReason.Protocol,
        e.message,
    )
    // The detail is the server's own sentence — it is the only place the reason exists.
    SyncException.Kind.FORBIDDEN -> SyncStatus.Failed(SyncFailureReason.Rejected, e.message)
    SyncException.Kind.TOO_MANY_REQUESTS -> SyncStatus.Failed(SyncFailureReason.TooManyRequests)
    SyncException.Kind.SERVER_ERROR -> SyncStatus.Failed(SyncFailureReason.ServerError, e.message)
}

/**
 * Debounce for auto-pushing local edits: a burst of quick changes (bulk import, rename autosaving each
 * keystroke) coalesces into one sync. Small enough that an edit reaches other devices in ~a second, big
 * enough not to push on every keystroke.
 */
private const val PUSH_DEBOUNCE_MS = 1500L

/**
 * Reconnect backoff for the live-pull WS subscription ([SyncCoordinator.startWatch]): after a drop wait
 * [WATCH_RETRY_MIN_MS] and double up to a ceiling of [WATCH_RETRY_MAX_MS]. The minimum is small so a
 * short network dip recovers fast; the ceiling caps retry frequency during a long server outage (or dead
 * token) — ~once a minute, no battery drain. A live signal resets the delay to the minimum.
 */
private const val WATCH_RETRY_MIN_MS = 1_000L
private const val WATCH_RETRY_MAX_MS = 60_000L

/**
 * Backoff for retrying a sync that failed with a network error ([SyncCoordinator.scheduleNetworkRetry]):
 * the minimum is small enough that the post-unlock radio race on mobile heals within seconds, the
 * ceiling caps the retry rate during a long outage (the reachability trigger usually recovers first).
 */
private const val SYNC_RETRY_MIN_MS = 5_000L
private const val SYNC_RETRY_MAX_MS = 60_000L

/**
 * Cryptographically random 128-bit deviceId as hex. 16 bytes from the libsodium CSPRNG via
 * [VaultCrypto.newSalt] (not `kotlin.random.Random`, which isn't crypto-grade): deviceId isn't a
 * secret, but it's part of the biometric key alias and the LWW tie-break, so predictability is undesirable.
 */
private fun randomDeviceId(crypto: VaultCrypto): String = crypto.newSalt().toHex()
