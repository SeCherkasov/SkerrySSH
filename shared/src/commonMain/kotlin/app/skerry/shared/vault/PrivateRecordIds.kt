package app.skerry.shared.vault

import com.ionspin.kotlin.crypto.generichash.GenericHash
import com.ionspin.kotlin.crypto.kdf.Kdf

/** Addressable across devices sharing a data key, without exposing a dictionary of endpoints. */
@OptIn(ExperimentalUnsignedTypes::class)
internal fun DataKey.privateRecordId(type: RecordType, identity: String): String {
    val copy = bytes.toUByteArray()
    val key = try {
        Kdf.deriveFromKey(1u, 32, "skerryid", copy)
    } finally {
        copy.fill(0u)
    }
    return try {
        val input = "${type.name}\u0000$identity".encodeToByteArray()
        GenericHash.genericHash(input.asUByteArray(), 32, key).toByteArray().toHexString()
    } finally {
        key.fill(0u)
    }
}

internal fun VaultRecord.hasLegacyAddress(): Boolean = when (type) {
    RecordType.TERMINAL_HISTORY -> id.startsWith("termhist:")
    RecordType.KNOWN_HOST -> '\u001F' in id
    else -> false
}

/** Authenticate the old metadata before translating it. Preserve the original LWW clock, including deletes. */
internal fun VaultRecord.withPrivateAddress(crypto: VaultCrypto, key: DataKey): VaultRecord? {
    if (!hasLegacyAddress()) return this
    val clear = crypto.open(key, blob, recordAad(this)) ?: return null
    return try {
        val updated = copy(id = key.privateRecordId(type, id))
        updated.copy(blob = crypto.seal(key, clear, recordAad(updated)))
    } finally {
        clear.fill(0)
    }
}
