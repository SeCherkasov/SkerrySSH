package app.skerry.shared.vault

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Compaction drops the sync record. Keep its authenticated clock locally so a full pull
// cannot revive a deleted secret and an intentional restore can outrank the deletion.
@Serializable
internal class LibraryVersion(val type: RecordType, val version: Long, val deviceId: String) {
    // Like a tombstone in FileVault.outranks, the clock belongs to the id even across type reuse.
    fun supersedes(record: VaultRecord): Boolean =
        version > record.version || (version == record.version && deviceId >= record.deviceId)
}

// Include trash itself: a purged snapshot can contain the entire secret. Known-host pins
// retain their tombstones. Device-local history and capped run events need no restore clock.
private val versionedTypes = setOf(
    RecordType.HOST, RecordType.TUNNEL, RecordType.RUNBOOK, RecordType.SNIPPET,
    RecordType.GROUP, RecordType.LIBRARY_ORDER,
    RecordType.CREDENTIAL, RecordType.IDENTITY, RecordType.TRUSTED_CA, RecordType.TRASH,
    RecordType.TEAM, RecordType.TEAM_IDENTITY, RecordType.TEAM_PEER, RecordType.SETTINGS,
)
private val versionsAad = "skerry.vault.compacted-library.v1".encodeToByteArray()

internal fun VaultMeta.libraryVersions(crypto: VaultCrypto, key: DataKey): Map<String, LibraryVersion> {
    val box = compactedLibrary ?: return emptyMap()
    val bytes = checkNotNull(crypto.open(key, box, versionsAad))
    return try {
        Json.decodeFromString(bytes.decodeToString(throwOnInvalidSequence = true))
    } finally {
        bytes.fill(0)
    }
}

internal fun VaultMeta.withVersions(
    versions: Map<String, LibraryVersion>,
    crypto: VaultCrypto,
    key: DataKey,
): VaultMeta {
    if (versions.isEmpty()) return copy(compactedLibrary = null)
    val bytes = Json.encodeToString(versions).encodeToByteArray()
    return try {
        copy(compactedLibrary = crypto.seal(key, bytes, versionsAad))
    } finally {
        bytes.fill(0)
    }
}

internal fun VaultMeta.rememberDeletions(
    removed: List<VaultRecord>,
    crypto: VaultCrypto,
    key: DataKey,
): VaultMeta {
    val deletions = removed.filter { it.deleted && it.type in versionedTypes }
    if (deletions.isEmpty()) return this
    val versions = libraryVersions(crypto, key).toMutableMap()
    for (record in deletions) {
        // A server-supplied list of ids alone can never establish a version.
        val bytes = crypto.open(key, record.blob, recordAad(record)) ?: continue
        bytes.fill(0)
        if (versions[record.id]?.supersedes(record) != true) {
            versions[record.id] = LibraryVersion(record.type, record.version, record.deviceId)
        }
    }
    return withVersions(versions, crypto, key)
}
