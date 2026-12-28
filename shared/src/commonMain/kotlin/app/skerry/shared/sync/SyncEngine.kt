package app.skerry.shared.sync

import app.skerry.shared.vault.MergeResult
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import app.skerry.shared.vault.hasLegacyAddress
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Record types introduced after servers were already deployed in the field. They are pushed in a
 * separate, best-effort batch so a server that doesn't know one of them rejects only that batch
 * (see the push in [SyncEngine.sync]). A type joins this set when it ships and leaves it once every
 * supported server release accepts it.
 */
private val TYPES_NEWER_THAN_SOME_SERVERS =
    setOf(
        RecordType.TRASH, RecordType.RUNBOOK, RecordType.RUNBOOK_RUN, RecordType.TRUSTED_CA,
        RecordType.TEAM_PEER, RecordType.LIBRARY_ORDER,
    )

/**
 * How a server that predates one of [TYPES_NEWER_THAN_SOME_SERVERS] answers a push carrying it:
 * the type fails validation (400) or the route is absent (404). Every other failure of that batch
 * is a real one and belongs to the caller — not swallowed as "the server is just old".
 */
private val OLD_SERVER_REFUSALS = setOf(400, 404)

// Deployed servers share HTTP 413 between quota and request limits, without a machine-readable
// code. Recognize only their two explicit quota responses. Ambiguous or proxy refusals stop here.
private fun SyncException.isStorageQuota(): Boolean = status == 413 && when (message) {
    "account storage quota exceeded (the teams it owns count towards it)",
    "team space storage quota exceeded" -> true
    else -> false
}

/**
 * Where the delta sync cursor (`lastSyncVersion`) is stored, one per [key].
 *
 * The key is opaque to the store, and what it names is the caller's invariant: a cursor is only ever a
 * position in ONE server's history, so anything two servers can share is the wrong key. The account vault
 * files it under the whole link (`ServerLink.cursorKey`) — one account id names different accounts on a
 * home and a work instance, and sharing a cursor between them means every record at or below the other's
 * tip is never pulled (issue #242). A team space is keyed on the link AND the space, for the same
 * reason and through [KeyedStateStore].
 */
interface SyncStateStore {
    fun cursor(key: String): Long
    fun setCursor(key: String, cursor: Long)

    /**
     * Every key this store holds a cursor for. For the caller that has to forget a thing whose cursor it
     * filed under more than one link — a team space is synced on whichever server the device was on, and
     * clearing only the current one leaves a stale tip for a later re-join to resume from.
     */
    fun keys(): Set<String>
}

/** In-memory cursor (tests / ephemeral sessions). File persistence is a separate implementation. */
class InMemorySyncStateStore : SyncStateStore {
    private val cursors = mutableMapOf<String, Long>()
    override fun cursor(key: String): Long = cursors[key] ?: 0L
    override fun setCursor(key: String, cursor: Long) {
        cursors[key] = cursor
    }
    override fun keys(): Set<String> = cursors.keys.toSet()
}

/**
 * A [SyncStateStore] pinned to one [key], so a [SyncEngine] — which knows only the session it syncs —
 * keeps its cursor where its caller decided, not where the session's account id would put it.
 */
class KeyedStateStore(
    private val backing: SyncStateStore,
    private val pinnedKey: String,
) : SyncStateStore {
    // The passed key is the caller's idea of where its cursor goes; ignoring it is the whole point. The
    // property is named apart from the parameter on purpose — with both called `key`, dropping one
    // `this.` would turn this into a pass-through and silently re-key every cursor.
    override fun cursor(key: String): Long = backing.cursor(pinnedKey)
    override fun setCursor(key: String, cursor: Long) = backing.setCursor(pinnedKey, cursor)
    override fun keys(): Set<String> = setOf(pinnedKey)
}

/**
 * Outcome of one sync cycle. [rejected] counts incoming LWW winners whose blob failed
 * authentication against their claimed metadata and were NOT applied (a tampering/replay signal
 * from the server — see [app.skerry.shared.vault.MergeResult]); local records survived.
 */
data class SyncOutcome(
    val pulled: Int,
    val pushed: Int,
    val cursor: Long,
    val rejected: Int = 0,
    /** Applied record types across all pages. Legacy injected runners request a full refresh. */
    val changedTypes: Set<RecordType> = if (pulled > 0) RecordType.entries.toSet() else emptySet(),
)

/**
 * Client-side sync engine. Runs deltas between the local [Vault]
 * and the server via [SyncClient], resolving LWW conflicts inside [Vault.mergeRemote]. Operates on
 * ciphertext blobs — never decrypts the payload (zero-knowledge); the cursor is held by [SyncStateStore].
 *
 * One [sync] cycle: pull delta -> merge into vault -> push unconfirmed records -> pull after a push (to
 * pick up what was just pushed plus any concurrent remote changes, so the cursor doesn't skip
 * them). Requires an unlocked vault.
 */
class SyncEngine(
    private val client: SyncClient,
    private val vault: Vault,
    private val state: SyncStateStore = InMemorySyncStateStore(),
    /**
     * Current "what to sync" settings (account level). Read lazily each cycle, and re-read after
     * an incoming [RecordType.SETTINGS] record is applied in [drainPull], so a disable from
     * another device takes effect within the same cycle. Defaults to syncing everything (tests/
     * configs without the feature). See [SyncSettings].
     */
    private val settings: () -> SyncSettings = { SyncSettings() },
    /**
     * The other half of the filter, decided on the payload rather than on plaintext metadata: a
     * record that must stay on this device, neither pushed nor applied from another one. See
     * [DeviceLocalRecords]. Defaults to [DeviceLocalFilter.None] — what the engine did before the
     * rule existed, and the right answer for a vault that cannot hold such a record (a team space:
     * credentials are not shareable).
     */
    private val deviceLocal: DeviceLocalFilter = DeviceLocalFilter.None,
    /** Current write permission; read-only cycles still merge, compact and persist their cursor. */
    private val canPush: () -> Boolean = { true },
) {

    private val cycle = Mutex()
    private var confirmed: PushAcknowledgements? = null
    private var recovered = 0L

    /** Increment [recoveryGeneration] to recover even a server restore invisible to a delta GET. */
    suspend fun sync(session: SyncSession, recoveryGeneration: Long = 0): SyncOutcome = cycle.withLock {
        val previous = confirmed
        confirmed = null // A cancelled or failed cycle must not publish partial confirmations.
        var cursor = if (recoveryGeneration > recovered) 0L else state.cursor(session.accountId)
        var pushes = previous?.takeIf { it.resumes(session.accountId, cursor) }
            ?: PushAcknowledgements(session.accountId)
        var pulled = 0
        var rejected = 0
        val changedTypes = mutableSetOf<RecordType>()
        val onMerged = { m: MergeResult ->
            pulled += m.applied.size
            rejected += m.rejected.size
            m.applied.forEach { changedTypes += it.type }
        }

        var pushed = 0
        var restarted = false
        while (true) {
            cursor = drainPull(session, cursor, pushes, onMerged, trackReplays = cursor == 0L)
            val sent = if (pushes.rolledBack) 0 else pushChanges(session, pushes)
            pushed += sent
            // Only a pull can move the cursor past concurrent peer changes.
            if (sent > 0 && !pushes.rolledBack) cursor = drainPull(session, cursor, pushes, onMerged)
            if (!pushes.rolledBack) break
            // An empty GET can echo a stale cursor. If PUT reveals the restore, even records
            // skipped earlier in this pass must be sent before reporting success. Re-read the
            // restored settings first and bound the retry against a repeatedly regressing peer.
            check(!restarted) { "Sync cursor regressed during recovery" }
            restarted = true
            cursor = 0
            pushes = PushAcknowledgements(session.accountId)
        }

        val context = currentCoroutineContext()
        context.ensureActive()
        check(vault.isUnlocked)
        state.setCursor(session.accountId, cursor)
        context.ensureActive()
        recovered = maxOf(recovered, recoveryGeneration)
        if (canPush()) {
            pushes.complete(cursor)
            confirmed = pushes
        }
        SyncOutcome(pulled = pulled, pushed = pushed, cursor = cursor, rejected = rejected, changedTypes = changedTypes.toSet())
    }

    private suspend fun pushChanges(session: SyncSession, pushes: PushAcknowledgements): Int {
        val snapshot = outgoingSnapshot()
        val pending = pushes.pending(snapshot?.second.orEmpty())
        if (snapshot == null || pending.isEmpty()) return 0
        val (recentTypes, records) = pending.partition { it.type in TYPES_NEWER_THAN_SOME_SERVERS }
        return pushSnapshot(session, snapshot.first, records.pushBatches(), recentTypes.pushBatches(), pushes)
    }

    private suspend fun outgoingSnapshot(): Pair<Long, List<VaultRecord>>? {
        // A device-local decision opens the payload. Keep it, the settings and the record
        // snapshot under the same lock, then size and send the ciphertext outside the lock.
        val context = currentCoroutineContext()
        if (!canPush()) return null
        return vault.transaction {
            if (!canPush()) return@transaction null
            val filter = settings()
            vault.revision to vault.records().filter {
                context.ensureActive()
                !it.hasLegacyAddress() && filter.shouldSync(it.type, it.id) && !deviceLocal.blocksOutgoing(it)
            }
        }
    }

    /** Never keep sending a snapshot across cancellation, lock/unlock or a change to the filter. */
    private suspend fun checkSnapshot(revision: Long) {
        currentCoroutineContext().ensureActive()
        check(vault.isUnlocked && vault.revision == revision) { "Vault changed during sync" }
    }

    /** Returns the server failure for the batch policy to handle. Cancellation always propagates. */
    private suspend fun pushRefusal(
        session: SyncSession,
        batch: List<RemoteRecord>,
        revision: Long,
        pushes: PushAcknowledgements,
    ): SyncException? {
        checkSnapshot(revision)
        val refusal = try {
            // A push response can include a peer's higher cursor. Only drainPull may advance ours.
            pushes.pushed(batch, client.push(session, batch))
            null
        } catch (e: SyncException) {
            e
        }
        checkSnapshot(revision)
        return refusal
    }

    private suspend fun pushSnapshot(
        session: SyncSession,
        revision: Long,
        core: List<List<RemoteRecord>>,
        optional: List<List<RemoteRecord>>,
        pushes: PushAcknowledgements,
    ): Int {
        var pushed = 0
        val deferred = mutableListOf<DeferredPush>()

        suspend fun send(batch: List<RemoteRecord>, newer: Boolean, mayDefer: Boolean) {
            if (pushes.rolledBack || !canPush()) return
            val refusal = pushRefusal(session, batch, revision, pushes)
            when {
                refusal == null -> pushed += batch.size
                mayDefer && refusal.isStorageQuota() -> deferred += DeferredPush(batch, newer, pushed, refusal)
                newer && refusal.status in OLD_SERVER_REFUSALS -> {
                    // A single unknown type must not strand a supported TEAM_PEER pin (#319).
                    // Each subset already fits. Never split or retry a single-type refusal.
                    for (subset in optionalSubsets(batch)) send(subset, newer = true, mayDefer = mayDefer)
                }
                else -> throw refusal
            }
        }

        for (batch in core) send(batch, newer = false, mayDefer = true)
        for (batch in optional) send(batch, newer = true, mayDefer = true)
        retryDeferred(deferred, pushes, { pushed }) { pending ->
            send(pending.records, pending.newer, mayDefer = false)
        }
        return pushed
    }

    private suspend fun retryDeferred(
        deferred: List<DeferredPush>,
        pushes: PushAcknowledgements,
        sentCount: () -> Int,
        retry: suspend (DeferredPush) -> Unit,
    ) {
        // The server checks net growth per PUT. A subsequent shrink can make room for a
        // previously refused batch. Replay it at most once and only after another PUT succeeded.
        for (pending in deferred) {
            if (pushes.rolledBack) break
            if (sentCount() == pending.pushedBefore) throw pending.refusal
            retry(pending)
        }
    }

    private fun optionalSubsets(batch: List<RemoteRecord>): Collection<List<RemoteRecord>> {
        val byType = batch.groupBy { it.type }
        return if (byType.size == 1) emptyList() else byType.values
    }

    private class DeferredPush(
        val records: List<RemoteRecord>,
        val newer: Boolean,
        val pushedBefore: Int,
        val refusal: SyncException,
    )

    /** Pulls delta pages until an empty one (the server pages the delta), merging each page into the vault. */
    private suspend fun drainPull(
        session: SyncSession,
        from: Long,
        pushes: PushAcknowledgements,
        onMerged: (MergeResult) -> Unit,
        trackReplays: Boolean = false,
    ): Long {
        var cursor = from
        var local: MutableMap<String, VaultRecord>? = null
        // Filter is read once per drainPull and re-read only after an incoming SETTINGS record is
        // applied (it's a singleton, changes rarely) — not on every page (vault.records()+AEAD is costly).
        var filter = settings()
        while (true) {
            currentCoroutineContext().ensureActive()
            check(vault.isUnlocked)
            val page = client.pull(session, cursor)
            currentCoroutineContext().ensureActive()
            pushes.pulled(page, cursor)
            check(page.cursor >= 0) { "Invalid sync cursor" }
            if (pushes.rolledBack) return cursor
            if (page.records.isNotEmpty()) {
                // Index once for a nonempty full GET. Subsequent pages can add only rows the vault
                // accepted. The outgoing snapshot is still taken afresh after the last page.
                if (trackReplays && cursor == 0L && canPush()) {
                    local = vault.records().associateByTo(mutableMapOf()) { it.id }
                }
                val index = local
                filter = mergePage(page, filter) { result ->
                    if (index != null) result.applied.associateByTo(index) { it.id }
                    onMerged(result)
                }
            }
            // Compact after merge: otherwise a tombstone just merged from this same page would
            // immediately reappear in the vault. Idempotent — the list arrives on every pull while
            // the tombstone is still alive.
            if (page.compactedIds.isNotEmpty()) vault.compact(page.compactedIds)
            if (local != null) pushes.matchFullPull(page, local)
            if (page.records.isEmpty()) return cursor
            if (page.cursor <= cursor) return page.cursor // guard against looping if the cursor doesn't advance
            cursor = page.cursor
        }
    }

    private fun mergePage(page: RecordPage, initial: SyncSettings, onMerged: (MergeResult) -> Unit): SyncSettings {
        var filter = initial
        val incoming = page.records.mapNotNull { it.toVaultRecord() }
        // Shareable settings records are applied first (they control the filter): on
        // a fresh device, a "Snippets" disable must take effect before snippets from the
        // same page get applied. The filter is re-read after merging them.
        // Known edge case: if a disable arrives in the same page as a record of that type
        // pushed before the disable, that record is dropped (its serverSeq is past the
        // cursor). Re-enabling the type triggers a full re-pull that recovers it.
        val settingsRecords = incoming.filter {
            it.type == RecordType.SETTINGS &&
                filter.shouldSync(it.type, it.id) &&
                !deviceLocal.blocksIncoming(it)
        }
        if (settingsRecords.isNotEmpty()) {
            onMerged(vault.mergeRemote(settingsRecords))
            filter = settings()
        }
        val rest = incoming.filter {
            it.type != RecordType.SETTINGS &&
                filter.shouldSync(it.type, it.id) &&
                !deviceLocal.blocksIncoming(it)
        }
        if (rest.isNotEmpty()) onMerged(vault.mergeRemote(rest))
        return filter
    }

    /** `null` for an unrecognized server type (skipped; the server validates them, client stays resilient). */
    private fun RemoteRecord.toVaultRecord(): VaultRecord? {
        val recordType = RecordType.entries.firstOrNull { it.name == type } ?: return null
        return VaultRecord(id, recordType, version, updatedAt, deviceId, deleted, blob)
    }
}
