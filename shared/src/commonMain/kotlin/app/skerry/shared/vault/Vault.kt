package app.skerry.shared.vault

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Result of unlocking a [Vault]: success, wrong password, or an unreadable file. */
sealed interface UnlockResult {
    data object Success : UnlockResult
    data object WrongPassword : UnlockResult
    data object Corrupted : UnlockResult
}

/** Metadata only. A live record still has to authenticate when its payload is opened. */
enum class VaultRecordStatus { ABSENT, LIVE, UNAVAILABLE }

internal fun VaultRecord?.statusFor(type: RecordType): VaultRecordStatus = when {
    this == null -> VaultRecordStatus.ABSENT
    deleted || this.type != type -> VaultRecordStatus.UNAVAILABLE
    else -> VaultRecordStatus.LIVE
}

/**
 * Plaintext authentication material for self-hosted sync: the masterKey derivation salt and the
 * dataKey wrapper. Not secrets individually (the salt is public, the wrapper is ciphertext), but
 * they let another device derive the same masterKey from the master password and unwrap the
 * dataKey. Bytes are copies; the caller is free to wipe them.
 */
class SyncMeta internal constructor(val kdfSalt: ByteArray, val wrappedDataKey: ByteArray)

/**
 * Result of [Vault.mergeRemote]: [applied] are the LWW winners that were stored; [rejected] are
 * LWW winners whose blob failed AEAD authentication against their claimed metadata — a tampered
 * or replayed record from a compromised sync server (or garbage). Rejected records are NOT stored:
 * the local record (if any) survives untouched. Kept separate from [applied] so callers can
 * surface the rejection instead of silently dropping data.
 */
data class MergeResult(val applied: List<VaultRecord>, val rejected: List<VaultRecord>) {
    companion object {
        val EMPTY = MergeResult(emptyList(), emptyList())
    }
}

/**
 * Local encrypted record store (hosts/keys/identity). Key hierarchy and format: Argon2id → masterKey → dataKey, XChaCha20-Poly1305; crypto behind
 * [VaultCrypto]. Unlike [app.skerry.shared.host.HostStore], the vault has a lifecycle: while
 * locked, `dataKey` isn't in memory and any CRUD call throws [IllegalStateException].
 *
 * `dataKey` is never exposed: CRUD works with plaintext payloads, encryption/decryption with AAD
 * bound to the record's metadata (see [VaultRecord]) happens internally. The platform implementation is file-based
 * ([app.skerry.shared.vault.FileVault] on desktop). The implementation wipes passwords passed in.
 */
interface Vault {

    /**
     * Runs [block] under the vault's internal lock as a single atomic transaction: a composite
     * read-modify-write operation (e.g. reordering hosts) won't interleave with a concurrent
     * [mergeRemote] from background sync, which would otherwise let a reorder computed from a stale
     * snapshot overwrite a just-merged update. The lock is reentrant — nested CRUD calls inside
     * [block] re-acquire it. Default (fakes/single-threaded tests) just calls [block].
     */
    fun <T> transaction(block: () -> T): T = block()

    /** Whether the vault file already exists (to choose "create" vs "unlock" screen). */
    fun exists(): Boolean

    /** Whether the vault is unlocked (`dataKey` in memory). */
    val isUnlocked: Boolean

    /**
     * Monotonic in-memory catalog revision, including lock/unlock and key replacement. Reading it
     * must not wait for disk IO. Persistent vaults override it; stateless test/preview vaults use zero.
     * Used to discard a background projection prepared before a local edit or a lock.
     */
    val revision: Long get() = 0L

    /** Vault incarnation for terminal history. Stable across unlock and password rewrapping. */
    val historyGeneration: String? get() = null

    /**
     * Creates a new vault from scratch (salt + random dataKey + wrapper under the master
     * password), writes an empty file. The vault is unlocked after the call. Overwrites an
     * existing file — the caller checks [exists] beforehand.
     */
    fun create(password: CharArray)

    /**
     * Creates a vault with a GIVEN `dataKey` (Teams team-vault: dataKey = teamKey, stored as a
     * [RecordType.TEAM] record in the account vault, not wrapped in this file's meta). The vault is
     * unlocked after the call; open it later via [unlockWithDataKey]. The implementation takes
     * ownership of the given key (the caller doesn't wipe it — same contract as [unlockWithDataKey]).
     * The default throws: password vaults don't need this method.
     */
    fun createWithDataKey(dataKey: DataKey): Unit =
        throw UnsupportedOperationException("createWithDataKey is only supported by file vaults")

    /** Unlocks an existing vault; see [UnlockResult]. */
    fun unlock(password: CharArray): UnlockResult

    /**
     * Unlocks with the same `dataKey`, bypassing the master password — the biometrics path.
     * `dataKey` typically comes from [BiometricKeyStore.unwrap] (the `vault.bio` wrapper), wrapped
     * under the device's `bioKey`. The implementation **takes ownership** of the given [dataKey]
     * (the caller doesn't wipe it) and loads records from the file; [UnlockResult.Corrupted] if the
     * file can't be read. A key the file's key check refuses — a wrapper that outlived a key
     * replacement or a reset — gives [UnlockResult.WrongPassword] and leaves the vault locked; a file
     * written before the check existed is opened unchecked. Use only from the trusted biometrics path.
     */
    fun unlockWithDataKey(dataKey: DataKey): UnlockResult

    /**
     * Exports a **copy** of the current `dataKey` to enable biometrics (it gets wrapped under
     * `bioKey` and stored in `vault.bio`). `null` if the vault is locked. Returns a [DataKey] whose
     * bytes are `internal` — the UI can't read them; a copy so the caller can wipe it after
     * wrapping without touching the live key. The only sanctioned way to get `dataKey` out; keep the
     * result minimal and wipe it immediately (`bytes.fill(0)` is only accessible to `shared` code).
     */
    fun exportDataKey(): DataKey?

    /** Stable opaque address for a private identity. Implementations must never persist the input as an id. */
    fun privateRecordId(type: RecordType, identity: String): String = error("private records unsupported")

    /**
     * Adopts the account key onto disk (Phase A sync): if [newDataKey] differs from
     * the current one, rewraps it under [password] (fresh salt) and rewrites the metadata+file — the
     * device then unlocks the vault with this password and reads synced records even after a
     * restart, without signing in again. If the key matches the current one (the primary device
     * reconnecting with its own key) it's a **no-op**: metadata and password are left untouched to
     * avoid accidentally changing the vault password. Device-local AI settings are re-sealed under
     * the new key. Other records keep their old ciphertext and synced records arrive again via
     * pull. Requires an unlocked vault. The implementation wipes [password] and takes
     * ownership of [newDataKey]. Returns `true` if the key was adopted (changed), `false` otherwise.
     */
    fun adoptDataKey(newDataKey: DataKey, password: CharArray): Boolean

    /**
     * Re-encrypts every record (live and tombstone) under [newKey] and switches the active key to
     * it — a teamKey rotation (a member was removed, so future writes must use a key they don't
     * have). Each record's `version` is bumped by one and re-sealed with this device's id, so the
     * re-encrypted copy wins LWW and overwrites the server's old-key blob on the next sync; other
     * members that adopt [newKey] then decrypt it. Records unreadable under the current key are left
     * untouched (can't re-seal what we can't decrypt). Requires an unlocked vault; takes ownership of
     * [newKey]. Returns `true` on success.
     *
     * The default is not a silent no-op: because the method takes ownership of [newKey], a vault that
     * can't rotate would otherwise leak the key AND swallow the rotation without error (the team would
     * adopt a key nobody re-encrypted under). So the default wipes [newKey] and throws — only file
     * vaults back a rotation path; any other implementation must opt in explicitly.
     */
    fun rekeyRecords(newKey: DataKey): Boolean {
        newKey.bytes.fill(0)
        throw UnsupportedOperationException("rekeyRecords is only supported by file vaults")
    }

    /** Locks: wipes `dataKey` from memory. After this, [isUnlocked] == false. */
    fun lock()

    /**
     * Irreversibly resets the vault: wipes `dataKey`/metadata/records from memory and **deletes the
     * file** from disk. After the call, [exists] == false and [isUnlocked] == false — the vault
     * returns to its initial "not yet created" state.
     *
     * This is the emergency exit for a forgotten master password or a corrupted file: zero-knowledge
     * doesn't allow recovery, so the only alternative to a dead end is wiping everything and
     * starting over (Bitwarden/1Password model; deletion is irreversible, no backup is kept). Stored
     * secrets are lost; external data outside the vault file (host profiles, known_hosts) is outside
     * this contract — the caller cleans it up. Biometrics (`vault.bio`) is also removed by the
     * caller: the vault doesn't know about it. Idempotent: calling again / no file present is a no-op.
     */
    fun reset()

    /**
     * Stream of notifications about LOCAL vault mutations ([put]/[remove]) — no content, just a
     * "user changed something" signal. The sync coordinator subscribes, debounces, and pushes the
     * change to the server (live-sync: an edit on one device reaches others on its
     * own). NOT emitted on [mergeRemote]/[compact]: these are incoming/maintenance operations, and
     * re-pushing them would be redundant (LWW would reject it anyway) — this way a pull→merge chain
     * doesn't loop back into a push. Empty by default (fakes/implementations without sync); the file
     * vault overrides it.
     */
    val localChanges: Flow<Unit> get() = emptyFlow()

    /** Metadata for recognized records, including tombstones (`deleted=true`); the caller filters. */
    fun records(): List<VaultRecord>

    /**
     * An id held by multiple records, an unrecognized record, a tombstone or a different type is unavailable.
     * Use under [transaction] with [openPayload] when only a missing id permits creation.
     */
    fun recordStatus(id: String, type: RecordType): VaultRecordStatus {
        val matches = records().filter { it.id == id }
        return if (matches.size > 1) VaultRecordStatus.UNAVAILABLE else matches.firstOrNull().statusFor(type)
    }

    /**
     * The masterKey derivation salt and dataKey wrapper for sync authentication. `null` if the
     * vault is locked. From these the caller (knowing the master password) derives the
     * authKey/SRP verifier and can unwrap the dataKey on a new device — see [SyncMeta].
     */
    fun syncMeta(): SyncMeta?

    /**
     * Merges records from sync using the LWW rule: for each, the
     * one with the greater (`version`, then lexicographic `deviceId`) wins; otherwise the local one
     * stays. Before a winner is stored its blob is trial-decrypted against the metadata it claims
     * (the AAD binds id/type/version/deviceId/deleted/updatedAt): a blob that doesn't authenticate —
     * a replayed ciphertext with a bumped version, a forged tombstone, garbage — is rejected and the
     * local record survives (see [MergeResult]). Winners that authenticate are stored **as-is**
     * (blob/version/deviceId/deleted verbatim) — version isn't bumped, the payload isn't
     * re-encrypted, so Lamport counters stay consistent across devices.
     * Requires an unlocked vault (metadata is needed for the atomic write).
     */
    fun mergeRemote(remote: List<VaultRecord>): MergeResult

    /** Decrypted record payload; `null` if the record doesn't exist, is deleted (tombstone), or the blob fails AEAD. */
    fun openPayload(id: String): ByteArray?

    /**
     * [openPayload] for a record this vault does not (yet) hold — the incoming half of a sync
     * cycle, inspected before [mergeRemote] decides anything. Same trial decryption as the merge:
     * the blob is opened against the metadata [record] claims, so a payload only comes back when it
     * authenticates. `null` for a tombstone (the same refusal as [openPayload]: a deleted record's
     * blob is kept for sync but never exposed) and for a blob under another key; a locked vault
     * throws, as every other read on this interface does.
     *
     * Exists so a sync policy can be decided on what a record *is* rather than on its plaintext
     * metadata — [app.skerry.shared.sync.DeviceLocalRecords]. `null` there means "this blob did not
     * open", which the caller reads as evidence and acts on; an implementation that simply cannot
     * open anything must NOT answer it, or every credential silently stops being pushed with nothing
     * logged and nothing on screen. So the default throws, as [rekeyRecords] does: only a vault that
     * really encrypts can be asked, and a missing override is loud the first time it is.
     */
    fun openRecordPayload(record: VaultRecord): ByteArray? =
        throw UnsupportedOperationException("openRecordPayload is only supported by vaults that encrypt")

    /**
     * Upsert: seals [payload] under `dataKey` (AAD binds the full record metadata — see
     * [VaultRecord]) and stores a record with this [id]/[type], bumping `version` and updating
     * `updatedAt`.
     */
    fun put(id: String, type: RecordType, payload: ByteArray)

    /**
     * Ordered upserts and tombstones; repeated ids bump versions in order. FileVault persists the entire batch
     * once, all-or-nothing, and emits one local-change signal only after success. Payloads remain
     * caller-owned. The default supports non-persistent fakes via ordinary puts and removes.
     */
    fun putAll(writes: List<VaultWrite>): Unit = transaction {
        writes.forEach { if (it.deleted) remove(it.id) else put(it.id, it.type, it.payload) }
    }

    /**
     * [put] with a version floor: the stored record gets `max(current + 1, minVersion)`. Used to
     * restore a record from the trash ([TrashStore.restore]) — the tombstone that deleted it may
     * still exist on devices that haven't compacted it, and a plain [put] on a device that already
     * did would restart at version 1 and lose LWW against them, deleting the record again.
     *
     * The default just delegates to [put] (fakes/vaults without versioned restore); file vaults
     * override it.
     */
    fun putAtLeast(id: String, type: RecordType, payload: ByteArray, minVersion: Long) {
        put(id, type, payload)
    }

    /**
     * Soft-deletes a record (tombstone): `deleted=true`, `version++`. The tombstone blob is
     * re-sealed with an **empty** payload so its bumped version and `deleted=true` are covered by
     * the AEAD tag (other devices authenticate the deletion) and the deleted secret doesn't linger
     * in the file. Unknown id is a no-op.
     */
    fun remove(id: String)

    /**
     * Physically forgets TOMBSTONES by id (compaction) — removes them from storage for good, without
     * a new tombstone and without bumping `version`, unlike [remove]. Called by sync for tombstones
     * the server has marked fully propagated (every device on the account has read them): otherwise
     * the client would keep re-pushing old tombstones forever and they'd resurrect on the server after
     * purge. Removes ONLY records with `deleted=true`: if a live (newer, not yet sent) version exists
     * locally for the same id, it's left untouched, or un-pushed data would be lost. Unknown id is a
     * no-op. No-op by default (fakes/implementations without sync); the file vault overrides it.
     * Requires an unlocked vault.
     */
    fun compact(ids: List<String>) {}

    /**
     * Physically drops every record whose [RecordType] is in [types], keeping the key, metadata, and
     * unlock state — a soft reset used when a revoked device is reactivated and must become a fresh
     * mirror of the server ([app.skerry.shared.sync.SyncCoordinator] follows this with a full re-pull).
     *
     * Unlike [remove] it does NOT tombstone the dropped records (a tombstone would re-inflate the very
     * tombstones a server-side purge just removed) and does NOT emit [localChanges] (there's nothing to
     * push — the caller repopulates from the server). Unlike [reset] the vault stays unlocked with the
     * same dataKey and file. The caller scopes [types] to the sync-capable types so device-local data
     * (e.g. terminal history) survives. Unknown/unparsed records are left untouched — they never push, so
     * they carry no resurrection risk, and the re-pull restores the server's copy.
     *
     * This drops matching records indiscriminately — live AND local tombstones. A deletion this device made
     * but never managed to push is therefore reverted (the record returns live on the re-pull if the server
     * still holds it). That is the intended contract for reactivation: a revoked device could not push
     * anyway, so its unsynced edits — additions and deletions alike — are discarded in favor of the server
     * snapshot. No-op by default (fakes); the file vault overrides it. Requires an unlocked vault.
     *
     * [keep] spares individual records of those very types: scoping by type alone is not enough once
     * a record can be device-local by what it *holds* rather than by what it is
     * ([app.skerry.shared.sync.DeviceLocalFilter.survivesClear] — a file-backed credential is never
     * pushed, so the re-pull would not bring it back and the clear would simply destroy it). It is
     * deliberately NOT "everything the push refuses": a blob this vault can no longer open is refused
     * by the push too, and sparing that one keeps a dead record squatting on an id the server holds a
     * readable copy of. Anything less loses data, anything more keeps a record the re-pull cannot
     * replace. [keep] runs under the vault's lock and may read the vault back (it has to, to judge a
     * payload), so an implementation's lock must be reentrant — as [transaction] already requires.
     */
    fun clearRecords(types: Set<RecordType>, keep: (VaultRecord) -> Boolean = { false }) {}

    /**
     * Changes the master password: rewraps the same `dataKey` under the new password (records aren't
     * re-encrypted). `false` if [oldPassword] is wrong. Requires an unlocked vault.
     */
    fun changePassword(oldPassword: CharArray, newPassword: CharArray): Boolean

    /**
     * Verifies the master password **without changing state**: derives masterKey from the current
     * salt and unwraps `wrappedDataKey`. `true` means the password is correct. Doesn't touch the
     * session (`dataKey` isn't reissued, records aren't reread); on a locked vault, `false` (no
     * metadata to check against). Used to re-confirm identity before a sensitive action — copying a
     * password to the clipboard — without unlocking again. The password is wiped.
     */
    fun verifyPassword(password: CharArray): Boolean

    /**
     * Re-wrap the CURRENT dataKey under [password], leaving the key and the records alone: the vault
     * starts unlocking with [password] and nothing else changes. Requires an unlocked vault; `false` if
     * the vault is locked or the implementation doesn't support it.
     *
     * Unlike [changePassword] this does not verify an old password — the caller must have established the
     * user's intent by other means. The one such caller is the sync connect flow (issue #28), which needs
     * the vault to end up on the account password after the user confirmed exactly that, in the case
     * [adoptDataKey] refuses to help with: the account key already IS this vault's key, so there is no key
     * to adopt, only a wrap to redo. The password is wiped.
     */
    fun rewrapUnder(password: CharArray): Boolean {
        password.fill(' ')
        return false
    }
}
