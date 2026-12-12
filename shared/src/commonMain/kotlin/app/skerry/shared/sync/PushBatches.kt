package app.skerry.shared.sync

import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.VaultRecord
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// ServerConfig's default SKERRY_MAX_BODY_BYTES applies to the whole UTF-8 request.
private const val MAX_PUSH_BYTES = 4L * 1024 * 1024

// The wire DTOs and the Ktor transport live in jvmSharedMain for both clients.
internal expect val emptyPushBytes: Int
internal expect fun RemoteRecord.encodedRecordBytes(): Long

/**
 * Preflight the complete snapshot before the first PUT. Only references to the original ciphertext
 * are retained. The transport encodes one batch at a time, never the entire library.
 */
internal suspend fun List<VaultRecord>.pushBatches(): List<List<RemoteRecord>> {
    val context = currentCoroutineContext()
    val batches = mutableListOf<List<RemoteRecord>>()
    var batch = mutableListOf<RemoteRecord>()
    var used = emptyPushBytes.toLong()
    for (record in sortedBy { it.pushOrder() }) {
        context.ensureActive()
        val remote = with(record) { RemoteRecord(id, type.name, version, updatedAt, deviceId, deleted, blob) }
        val bytes = remote.encodedRecordBytes()
        if (emptyPushBytes + bytes > MAX_PUSH_BYTES) {
            throw SyncException(SyncException.Kind.RECORD_TOO_LARGE, remote.type)
        }
        // Every additional array element costs a comma, even if its metadata is entirely ASCII.
        if (batch.isNotEmpty() && used + 1 + bytes > MAX_PUSH_BYTES) {
            batches += batch
            batch = mutableListOf()
            used = emptyPushBytes.toLong()
        }
        if (batch.isNotEmpty()) used++
        batch += remote
        used += bytes
    }
    if (batch.isNotEmpty()) batches += batch
    return batches
}

// A peer can pull between PUTs. Publish settings before filtered content, prerequisites before
// their users, and orders after their entries. Retire a credential only after its hosts change.
// References are encrypted, so this is a stable type order, not a cross-request transaction.
private fun VaultRecord.pushOrder(): Int = when (type) {
    RecordType.SETTINGS -> 0
    RecordType.CREDENTIAL, RecordType.IDENTITY, RecordType.TEAM_IDENTITY -> if (deleted) 4 else 1
    RecordType.TEAM_PEER -> 1
    RecordType.TUNNEL, RecordType.RUNBOOK_RUN -> 3
    RecordType.GROUP, RecordType.LIBRARY_ORDER -> 5
    else -> 2
}
