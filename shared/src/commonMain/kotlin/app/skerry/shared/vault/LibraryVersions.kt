package app.skerry.shared.vault

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Compaction drops the sync record, but Git snapshots can deliberately reuse a deleted id.
// Keep only its local authenticated version floor. No payload, pushable record or TOML field.
@Serializable
internal class LibraryVersion(val type: RecordType, val version: Long, val deviceId: String) {
    // Same ordering as FileVault.outranks, including concurrent edits at the same version.
    fun supersedes(record: VaultRecord): Boolean = type == record.type &&
        (version > record.version || (version == record.version && deviceId >= record.deviceId))
}

private val libraryTypes = setOf(
    RecordType.HOST, RecordType.TUNNEL, RecordType.RUNBOOK, RecordType.SNIPPET,
    RecordType.GROUP, RecordType.LIBRARY_ORDER,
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
    val library = removed.filter { it.deleted && it.type in libraryTypes }
    if (library.isEmpty()) return this
    val versions = libraryVersions(crypto, key).toMutableMap()
    for (record in library) {
        // A server-supplied list of ids alone can never establish a version.
        val bytes = crypto.open(key, record.blob, recordAad(record)) ?: continue
        bytes.fill(0)
        if (versions[record.id]?.supersedes(record) != true) {
            versions[record.id] = LibraryVersion(record.type, record.version, record.deviceId)
        }
    }
    return withVersions(versions, crypto, key)
}
