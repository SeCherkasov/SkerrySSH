package app.skerry.shared.sync

import app.skerry.shared.vault.VaultRecord
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * One engine, one live link/space. Only a completed cycle can hand its confirmations to the next
 * one. No ciphertext, payload, tokens or on-disk state. A version alone cannot distinguish a
 * re-seal, a tie between devices or an id reused after compaction.
 */
internal class PushAcknowledgements(private val accountId: String) {
    private var confirmed = mutableMapOf<String, Stamp>()
    private var fullPull: MutableMap<String, Stamp>? = null
    val replayCount: Int get() = fullPull?.size ?: 0
    private var cursor = 0L
    private var pushCursor = 0L
    private var acknowledgedCursor = 0L
    var rolledBack = false
        private set

    fun resumes(account: String, from: Long) = accountId == account && from > 0 && from == cursor

    fun complete(at: Long) {
        fullPull = null
        cursor = at
        pushCursor = at
    }

    /** Discard confirmations for filtered, removed or changed records before batching. */
    suspend fun pending(local: List<VaultRecord>): List<VaultRecord> {
        val context = currentCoroutineContext()
        val previous = confirmed
        confirmed = mutableMapOf()
        return local.filter { record ->
            context.ensureActive()
            val old = previous[record.id]
            if (old != null && old == record.stamp()) {
                confirmed[record.id] = old
                false
            } else {
                true
            }
        }
    }

    fun pulled(page: RecordPage, since: Long) {
        // Pages may still be catching up with our PUT. Only the end of the delta proves
        // a confirmed write vanished between the PUT and the follow-up GET.
        val terminal = page.records.isEmpty() || page.cursor == since
        if (page.cursor < since || (terminal && page.cursor < acknowledgedCursor)) {
            confirmed.clear()
            rolledBack = true
            return
        }
        for (remote in page.records) {
            val old = confirmed[remote.id] ?: continue
            if (old != remote.stamp()) {
                // Even a rejected, unknown or older remote version contradicts a prior confirmation.
                confirmed.remove(remote.id)
            }
        }
        for (id in page.compactedIds) confirmed.remove(id)
        pushCursor = maxOf(pushCursor, since)
    }

    /**
     * A full GET still needs a PUT, but an exact replay need not advance the readable cursor.
     * Only local rows and authenticated merge winners can contribute keys or metadata.
     */
    fun matchFullPull(page: RecordPage, local: MutableMap<String, VaultRecord>) {
        val matches = fullPull ?: mutableMapOf<String, Stamp>().also { fullPull = it }
        for (id in page.compactedIds) {
            if (local[id]?.deleted == true) {
                local.remove(id)
                matches.remove(id)
            }
        }
        for (remote in page.records) {
            val record = local[remote.id] ?: continue
            if (record.matches(remote)) {
                matches[record.id] = record.stamp()
            } else {
                matches.remove(record.id)
            }
        }
    }

    private fun VaultRecord.matches(remote: RemoteRecord): Boolean =
        type.name == remote.type && version == remote.version && updatedAt == remote.updatedAt &&
            deviceId == remote.deviceId && deleted == remote.deleted && blob.contentEquals(remote.blob)

    fun pushed(batch: List<RemoteRecord>, response: RecordPage) {
        // The account GET echoes "since" on an empty page. PUT can be the first indication of
        // a restored server. Never advance the pull cursor from this response.
        if (response.cursor < pushCursor) {
            rolledBack = true
            return
        }
        pushCursor = response.cursor
        val winners = response.records.groupBy { it.id }
        for (sent in batch) {
            val winner = winners[sent.id]?.singleOrNull() ?: continue
            // RemoteRecord's generated equality compares arrays by reference.
            if (sent.copy(blob = winner.blob) == winner && sent.blob.contentEquals(winner.blob)) {
                val stamp = sent.stamp()
                // Purging a trailing tombstone leaves the account sequence returned by PUT
                // ahead of the last readable row. Only a new winner needs to reach that tip.
                if (fullPull?.remove(sent.id) != stamp) {
                    acknowledgedCursor = maxOf(acknowledgedCursor, response.cursor)
                }
                confirmed[sent.id] = stamp
            }
        }
    }

    private data class Stamp(
        val type: String,
        val version: Long,
        val updatedAt: String,
        val deviceId: String,
        val deleted: Boolean,
        val digest: ByteString,
    )

    private fun VaultRecord.stamp() = Stamp(type.name, version, updatedAt, deviceId, deleted, blob.toByteString().sha256())
    private fun RemoteRecord.stamp() = Stamp(type, version, updatedAt, deviceId, deleted, blob.toByteString().sha256())
}
