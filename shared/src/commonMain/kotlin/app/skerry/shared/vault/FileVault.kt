package app.skerry.shared.vault

import app.skerry.shared.ai.AiSettingsStore
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import okio.FileSystem
import okio.Path

/**
 * File-backed [Vault] over okio (desktop JVM + Android), I/O behind [FileSystem] (desktop/mobile
 * pass `FileSystem.SYSTEM`, tests pass `FakeFileSystem`): records are cached in memory, the file is
 * rewritten atomically (tmp + [FileSystem.atomicMove]); an unreadable file on unlock yields
 * [UnlockResult.Corrupted].
 *
 * `dataKey` lives in memory only between [unlock]/[create] and [lock], never leaving the class.
 * Record timestamps come from [now] (injected — commonMain has no platform clock; tests pass a
 * deterministic stub).
 *
 * State is atomic: mutators write the new snapshot to disk ([writeFile]) and only commit it to
 * fields after success. A failed write leaves the cache, `meta`, and `dataKey` unchanged, so the
 * file never goes out of sync. All public methods are synchronized (the vault is called from UI
 * coroutines and potentially background sync) via the multiplatform [SynchronizedObject]. Passed-in
 * passwords are wiped.
 */
class FileVault(
    private val path: Path,
    private val crypto: VaultCrypto,
    private val deviceId: String,
    private val fileSystem: FileSystem,
    // Hook to tighten the tmp file to 0600 before atomicMove (desktop passes PrivateConfig.harden).
    // Defaults to no-op: FakeFileSystem tests and Android (filesDir is UID-private) leave permissions alone.
    // Kept before [now] so [now] stays the last parameter (trailing-lambda call sites).
    private val harden: (Path) -> Unit = {},
    private val now: () -> String,
) : Vault {

    private val fileCodec = VaultFileCodec(path, fileSystem, harden)
    private val lock = SynchronizedObject()
    private var dataKey: DataKey? = null
    private var meta: VaultMeta? = null
    private var records = IndexedVaultRecords()
    private var duplicateIds = emptySet<String>()
    private val catalogRevision = atomic(0L)
    override val revision: Long get() = catalogRevision.value

    // Unknown records survive rewrites and reserve their ids without entering the sync catalog.
    private var unknownRecords = UnknownVaultRecords()

    override fun <T> transaction(block: () -> T): T = synchronized(lock) { block() }

    // "Local mutation" signal for live-sync (see [Vault.localChanges]). replay=0 + DROP_OLDEST: the
    // signal is idempotent (only the fact of a change matters, not the count), and tryEmit with no
    // subscriber must neither block the mutator nor throw. Emitted AFTER a successful commit (after
    // writeFile), regardless of whether the sync coordinator is subscribed.
    private val _localChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val localChanges: Flow<Unit> = _localChanges

    override fun exists(): Boolean = fileSystem.exists(path)

    override val isUnlocked: Boolean get() = synchronized(lock) { dataKey != null }
    override val historyGeneration: String? get() = synchronized(lock) { meta?.historyGenerationId() }

    override fun create(password: CharArray): Unit = synchronized(lock) {
        try {
            val salt = crypto.newSalt()
            val masterKey = crypto.deriveMasterKey(password, salt)
            val freshDataKey = crypto.newDataKey()
            val wrapped = crypto.wrapDataKey(masterKey, freshDataKey)
            masterKey.bytes.fill(0)
            val newMeta = VaultMeta(FORMAT_VERSION, salt, wrapped, keyCheckFor(freshDataKey))
            try {
                fileCodec.write(newMeta, emptyList(), emptyList())
            } catch (e: Throwable) {
                freshDataKey.bytes.fill(0) // write failed — key doesn't go anywhere
                throw e
            }
            dataKey?.bytes?.fill(0) // don't orphan the old key on repeated create
            dataKey = freshDataKey
            meta = newMeta
            unknownRecords = UnknownVaultRecords()
            replaceRecords(emptyList())
        } finally {
            password.fill(' ')
        }
    }

    override fun createWithDataKey(dataKey: DataKey): Unit = synchronized(lock) {
        // meta.wrappedDataKey is intentionally empty: this vault's key lives elsewhere (a TEAM
        // record in the account vault); the password-based unlock() path isn't used for these files.
        val newMeta = VaultMeta(FORMAT_VERSION, crypto.newSalt(), ByteArray(0), keyCheckFor(dataKey))
        try {
            fileCodec.write(newMeta, emptyList(), emptyList())
        } catch (e: Throwable) {
            dataKey.bytes.fill(0) // write failed — don't keep the passed-in key in memory
            throw e
        }
        this.dataKey?.bytes?.fill(0)
        this.dataKey = dataKey
        meta = newMeta
        unknownRecords = UnknownVaultRecords()
        replaceRecords(emptyList())
    }

    override fun unlock(password: CharArray): UnlockResult = synchronized(lock) {
        try {
            val body = runCatching {
                fileCodec.read()
            }.getOrElse { return@synchronized UnlockResult.Corrupted }
            val masterKey = crypto.deriveMasterKey(password, body.meta.salt)
            val unwrapped = crypto.unwrapDataKey(masterKey, body.meta.wrappedDataKey)
            masterKey.bytes.fill(0)
            if (unwrapped == null) return@synchronized UnlockResult.WrongPassword
            dataKey?.bytes?.fill(0) // repeated unlock must not orphan the previous key
            dataKey = unwrapped
            adoptBody(body)
            migrateLegacyRecords()
            migratePrivateAddresses()
            recordKeyCheck()
            UnlockResult.Success
        } finally {
            password.fill(' ')
        }
    }

    override fun unlockWithDataKey(dataKey: DataKey): UnlockResult = synchronized(lock) {
        val body = runCatching {
            fileCodec.read()
        }.getOrElse {
            dataKey.bytes.fill(0) // nothing to assign — don't leave the passed-in key dangling in memory
            return@synchronized UnlockResult.Corrupted
        }
        val check = body.meta.keyCheck
        if (check != null && !opensKeyCheck(dataKey, check)) {
            dataKey.bytes.fill(0) // not this vault's key — stale wrapper, reset vault, rotated team key
            return@synchronized UnlockResult.WrongPassword
        }
        this.dataKey?.bytes?.fill(0) // repeated unlock must not orphan the previous key
        this.dataKey = dataKey // assign the passed-in key — the caller does not wipe it (see contract)
        adoptBody(body)
        migrateLegacyRecords()
        migratePrivateAddresses()
        UnlockResult.Success
    }

    override fun privateRecordId(type: RecordType, identity: String): String = synchronized(lock) {
        requireUnlocked().privateRecordId(type, identity)
    }

    override fun exportDataKey(): DataKey? = synchronized(lock) {
        dataKey?.let { DataKey(it.bytes.copyOf()) } // copy: the caller can wipe it without touching the live key
    }

    override fun adoptDataKey(newDataKey: DataKey, password: CharArray): Boolean = synchronized(lock) {
        try {
            val key = dataKey
            check(key != null) { "vault is locked" }
            // Same key (primary device reconnecting with its own) → don't rewrite meta, or the vault
            // password would be silently changed. Don't keep an extra key copy in memory.
            // Constant-time comparison: contentEquals bails on the first mismatch, and its timing
            // would let an attacker brute-force the key byte by byte.
            if (constantTimeEquals(newDataKey.bytes, key.bytes)) {
                newDataKey.bytes.fill(0)
                return@synchronized false
            }
            // Account records come back from sync. Device-only AI credentials have no such copy.
            // Persist the replacement and new wrapper together before forgetting the old key.
            val updated = records.map { it.resealLocalProvider(key, newDataKey) }
            rewrapMeta(newDataKey, password, updated)
            key.bytes.fill(0) // old key no longer needed
            dataKey = newDataKey
            replaceRecords(updated)
            true
        } finally {
            password.fill(' ')
        }
    }

    private fun VaultRecord.resealLocalProvider(old: DataKey, new: DataKey): VaultRecord {
        if (type != RecordType.SETTINGS || id != AiSettingsStore.SETTINGS_ID) return this
        val plaintext = openRecord(old, this) ?: return this
        return try {
            copy(blob = crypto.seal(new, plaintext, recordAad(this)))
        } finally {
            plaintext.fill(0)
        }
    }

    override fun rewrapUnder(password: CharArray): Boolean = synchronized(lock) {
        try {
            val key = dataKey ?: return@synchronized false
            rewrapMeta(key, password)
            true
        } finally {
            password.fill(' ')
        }
    }

    /** Persist new metadata binding [key] to [password] (fresh salt + wrap); commits [meta] on success. */
    private fun rewrapMeta(key: DataKey, password: CharArray, updated: List<VaultRecord> = records) {
        val newSalt = crypto.newSalt()
        val newMaster = crypto.deriveMasterKey(password, newSalt)
        val newWrapped = try {
            crypto.wrapDataKey(newMaster, key)
        } finally {
            newMaster.bytes.fill(0)
        }
        val current = session()
        val versions = if (key === dataKey) current.compactedLibrary else null
        val newMeta = VaultMeta(
            FORMAT_VERSION, newSalt, newWrapped, keyCheckFor(key), versions,
            historyGeneration = current.historyGenerationId(),
        )
        writeFile(newMeta, updated)
        meta = newMeta
    }

    override fun rekeyRecords(newKey: DataKey): Boolean = synchronized(lock) {
        val oldKey = dataKey
        if (oldKey == null) {
            newKey.bytes.fill(0) // locked — don't leave the passed-in key dangling
            throw IllegalStateException("vault is locked")
        }
        val currentMeta = session()
        val rekeyed = records.map { record ->
            // Re-seal only what we can decrypt under the old key; leave the rest (e.g. a not-yet-adopted
            // blob from a newer epoch). A live record carries its payload; a tombstone stays empty.
            val plaintext = crypto.open(oldKey, record.blob, recordAad(record)) ?: return@map record
            val version = record.version + 1
            val at = now()
            val payload = if (record.deleted) ByteArray(0) else plaintext
            val blob = crypto.seal(newKey, payload, recordAad(record.id, record.type, version, deviceId, record.deleted, at))
            plaintext.fill(0)
            record.copy(version = version, updatedAt = at, deviceId = deviceId, blob = blob)
        }
        val rekeyedMeta = currentMeta.copy(keyCheck = keyCheckFor(newKey))
            .withVersions(currentMeta.libraryVersions(crypto, oldKey), crypto, newKey)
        writeFile(rekeyedMeta, rekeyed) // commit after persist — a failed write leaves fields untouched
        meta = rekeyedMeta
        replaceRecords(rekeyed)
        oldKey.bytes.fill(0)
        dataKey = newKey
        _localChanges.tryEmit(Unit) // re-encrypted records need pushing
        true
    }

    override fun lock(): Unit = synchronized(lock) {
        dataKey?.bytes?.fill(0)
        dataKey = null
        meta = null
        replaceRecords(emptyList())
        unknownRecords = UnknownVaultRecords()
    }

    override fun reset(): Unit = synchronized(lock) {
        dataKey?.bytes?.fill(0)
        dataKey = null
        // wrappedDataKey is the key wrapped under the master password (ciphertext, useless without the
        // password); on irreversible reset, wipe it too so no key material lingers in the heap.
        meta?.wrappedDataKey?.fill(0)
        meta = null
        replaceRecords(emptyList())
        unknownRecords = UnknownVaultRecords()
        // mustExist=false: reset is idempotent and must not fail on an already-missing/broken file.
        fileSystem.delete(path, mustExist = false)
    }

    override fun records(): List<VaultRecord> = synchronized(lock) {
        requireUnlocked()
        records.toList()
    }

    override fun recordStatus(id: String, type: RecordType): VaultRecordStatus = synchronized(lock) {
        requireUnlocked()
        // A previous client may already have created a readable duplicate beside an opaque row.
        if (id in unknownRecords.ids || id in duplicateIds) VaultRecordStatus.UNAVAILABLE
        else records.getOrNull(records.indexOfId(id)).statusFor(type)
    }

    override fun syncMeta(): SyncMeta? = synchronized(lock) {
        val m = meta ?: return@synchronized null // meta exists only on an unlocked vault
        SyncMeta(m.salt.copyOf(), m.wrappedDataKey.copyOf()) // copies: the caller is free to wipe them
    }

    override fun mergeRemote(remote: List<VaultRecord>): MergeResult = synchronized(lock) {
        val key = requireUnlocked()
        val currentMeta = session()
        val versions = currentMeta.libraryVersions(crypto, key)
        val working = records.toMutableList()
        val positions = records.positions.toMutableMap()
        val applied = mutableListOf<VaultRecord>()
        val rejected = mutableListOf<VaultRecord>()
        for (incoming in remote) {
            val r = incoming.withPrivateAddress(crypto, key)
            if (r == null) {
                rejected += incoming
                continue
            }
            val index = positions[r.id] ?: -1
            val local = working.getOrNull(index)
            if (retypes(local, r)) {
                rejected += r
                continue
            }
            if (!outranks(local, r)) continue
            // Trial-decrypt before storing: the AAD binds the metadata the record claims, so a
            // compromised server can't roll a record back by replaying an old genuine ciphertext
            // with a bumped version, forge a tombstone from a live blob, or replace a readable
            // record with garbage. Records the current key can't authenticate are rejected, and
            // the local record (if any) survives.
            if (!authenticates(key, r)) {
                rejected += r
                continue
            }
            // An authentic pre-deletion ciphertext is still stale after local compaction.
            if (versions[r.id]?.supersedes(r) == true) continue
            if (index >= 0) working[index] = r else {
                positions[r.id] = working.size
                working += r
            }
            applied += r
        }
        commitWithVersions(working, versions, applied.map { it.id })
        MergeResult(applied, rejected)
    }

    /**
     * Whether [remote] would change the type of the record already holding its id. An id belongs to
     * one type for as long as a record holds it (see [store]) — through the sync path as well: a
     * server that hands back a record carrying another store's id and a type of its own choosing
     * would otherwise re-type it here, which is the very substitution the local rule refuses (#319).
     * Such a record joins `rejected`, where a forged one goes, and the local record survives.
     *
     * A tombstone does not hold the id here, though [store] treats it as holding one: the remote
     * record authenticates under this account's key, so it was written by one of our own devices
     * under the same rule, and refusing it would strand it for good — the cursor moves past a
     * rejection and only the server's compaction list would ever free the id.
     */
    private fun retypes(local: VaultRecord?, remote: VaultRecord) =
        local != null && !local.deleted && local.type != remote.type

    /** LWW: higher version wins; on a tie, the lexicographically larger deviceId wins. */
    private fun outranks(local: VaultRecord?, remote: VaultRecord) =
        local == null ||
            remote.version > local.version ||
            (remote.version == local.version && remote.deviceId > local.deviceId)

    override fun openPayload(id: String): ByteArray? = synchronized(lock) {
        val key = requireUnlocked()
        val index = records.indexOfId(id)
        if (index < 0) return@synchronized null
        val record = records[index]
        // A tombstone doesn't return a payload: the deleted record's blob is kept for sync but never exposed.
        if (record.deleted) return@synchronized null
        openRecord(key, record)
    }

    override fun openRecordPayload(record: VaultRecord): ByteArray? = synchronized(lock) {
        val key = requireUnlocked()
        if (record.deleted) return@synchronized null
        // Not looked up by id on purpose: the point is to read a record this vault does not hold
        // (or holds at another version). openRecord authenticates the blob against the metadata the
        // record claims, so a forged or replayed one yields null exactly as it does in mergeRemote.
        openRecord(key, record)
    }

    override fun put(id: String, type: RecordType, payload: ByteArray): Unit = store(id, type, payload, minVersion = 0L)

    override fun putAll(writes: List<VaultWrite>): Unit = synchronized(lock) {
        val key = requireUnlocked()
        if (writes.isEmpty()) return@synchronized
        val currentMeta = session()
        val versions = currentMeta.libraryVersions(crypto, key)
        val updated = records.sealWrites(writes, deviceId, now, versions) { payload, aad -> crypto.seal(key, payload, aad) }
        commitWithVersions(updated, versions, writes.map { it.id })
        _localChanges.tryEmit(Unit)
    }

    override fun putAtLeast(id: String, type: RecordType, payload: ByteArray, minVersion: Long): Unit =
        store(id, type, payload, minVersion)

    private fun store(id: String, type: RecordType, payload: ByteArray, minVersion: Long): Unit = synchronized(lock) {
        val key = requireUnlocked()
        val index = records.indexOfId(id)
        // The first write or merge of a restored id consumes its compacted version. Subsequent
        // edits (including each command in terminal history) already have the live clock.
        val versions = if (index < 0) session().libraryVersions(crypto, key) else emptyMap()
        // A record is located by id ALONE, and not every id is this device's to choose: a team id, a
        // peer's account id and a scope id all arrive from the sync server. Re-typing a record in place
        // would let a server that names a team after another store's record have this client overwrite
        // it — a verified peer fingerprint replaced by a team key, and the next rotation sealed to
        // whatever key the server publishes (#319). Only physical removal releases the id.
        require(index < 0 || records[index].type == type) { "record id already holds a ${records[index].type}" }
        val previous = maxOf(records.getOrNull(index)?.version ?: 0L, versions[id]?.version ?: 0L)
        check(previous < Long.MAX_VALUE)
        val version = maxOf(previous + 1, minVersion)
        val at = now()
        val blob = crypto.seal(key, payload, recordAad(id, type, version, deviceId, deleted = false, updatedAt = at))
        val record = VaultRecord(id, type, version, at, deviceId, deleted = false, blob = blob)
        val updated = records.toMutableList().also {
            if (index >= 0) it[index] = record else it += record
        }
        commitWithVersions(updated, versions, listOf(id))
        _localChanges.tryEmit(Unit) // commit succeeded → wake live-sync push
    }

    override fun remove(id: String): Unit = synchronized(lock) {
        val key = requireUnlocked()
        val currentMeta = session()
        val index = records.indexOfId(id)
        if (index < 0) return@synchronized
        val current = records[index]
        if (current.deleted) return@synchronized
        // The tombstone is re-sealed (not copied from the live blob): the AAD must cover the bumped
        // version and deleted=true, or other devices couldn't tell this deletion from one forged by
        // the sync server. The payload is empty — sync only needs an authenticated blob, and the
        // deleted secret shouldn't outlive the record. Works even when the old blob is unreadable
        // under the current key (adoptDataKey leftovers).
        val version = current.version + 1
        val at = now()
        // Stamped with THIS device, like every other write: the deviceId is the tie-break of the
        // last-writer-wins rule (here and on the server), so a tombstone wearing the original
        // author's id ties exactly with that author's own next edit — and a tie neither side can
        // break leaves the two devices permanently disagreeing about whether the record exists.
        val blob = crypto.seal(key, ByteArray(0), recordAad(current.id, current.type, version, deviceId, deleted = true, updatedAt = at))
        val tombstone = current.copy(deleted = true, version = version, updatedAt = at, deviceId = deviceId, blob = blob)
        val updated = records.toMutableList().also { it[index] = tombstone }
        commit(currentMeta, updated)
        _localChanges.tryEmit(Unit) // local delete → wake live-sync push
    }

    override fun compact(ids: List<String>): Unit = synchronized(lock) {
        requireUnlocked()
        if (ids.isEmpty()) return@synchronized
        val currentMeta = session()
        val drop = ids.toHashSet()
        // Only removes TOMBSTONES from the list: a live (newer, not-yet-pushed) record with the same
        // id is kept — the next push will carry it, or unpushed data would be lost.
        // Known-host revocations stay local even if a server requests their compaction.
        // For CAs and credentials rememberDeletions keeps the clock without a pushable record.
        val (removed, updated) = records.partition {
            it.id in drop && it.deleted && it.type != RecordType.KNOWN_HOST
        }
        if (updated.size == records.size) return@synchronized // nothing to compact — leave the file untouched
        commit(currentMeta.rememberDeletions(removed, crypto, requireUnlocked()), updated)
    }

    override fun clearRecords(types: Set<RecordType>, keep: (VaultRecord) -> Boolean): Unit = synchronized(lock) {
        requireUnlocked()
        if (types.isEmpty()) return@synchronized
        val currentMeta = session()
        // Keep records of other types (device-local or currently not synced): they never resurrect a
        // purged record because they're not pushed, and dropping them would lose local-only data. A
        // record [keep] spares is kept on exactly that reasoning, one record at a time.
        val kept = records.filterNot { it.type in types && !keep(it) }
        if (kept.size == records.size) return@synchronized // nothing of these types — leave the file untouched
        // Hard drop, no tombstone (see [Vault.clearRecords]) and no _localChanges: the caller re-pulls
        // the server snapshot, so records still on the server return and purged ones stay gone.
        commit(currentMeta, kept)
    }

    override fun changePassword(oldPassword: CharArray, newPassword: CharArray): Boolean = synchronized(lock) {
        try {
            val currentMeta = meta
            val key = dataKey
            check(currentMeta != null && key != null) { "vault is locked" }
            val oldMaster = crypto.deriveMasterKey(oldPassword, currentMeta.salt)
            val verified = crypto.unwrapDataKey(oldMaster, currentMeta.wrappedDataKey)
            oldMaster.bytes.fill(0)
            if (verified == null) return@synchronized false
            verified.bytes.fill(0) // only needed to verify the old password
            val newSalt = crypto.newSalt()
            val newMaster = crypto.deriveMasterKey(newPassword, newSalt)
            val newWrapped = crypto.wrapDataKey(newMaster, key)
            newMaster.bytes.fill(0)
            val newMeta = currentMeta.copy(
                salt = newSalt,
                wrappedDataKey = newWrapped,
                keyCheck = currentMeta.keyCheck ?: keyCheckFor(key),
                historyGeneration = currentMeta.historyGenerationId(),
            )
            writeFile(newMeta, records.toList()) // on failure meta is not swapped in
            meta = newMeta
            true
        } finally {
            oldPassword.fill(' ')
            newPassword.fill(' ')
        }
    }

    override fun verifyPassword(password: CharArray): Boolean = synchronized(lock) {
        try {
            // Verified against the metadata of the open session (as changePassword verifies the old
            // password): the vault must be unlocked. dataKey/records are untouched — this only verifies
            // identity. dataKey == null duplicates the meta == null condition (lock() clears both), but
            // makes the "unlocked vault only" invariant explicit and robust to a future meta-only read.
            val currentMeta = meta ?: return@synchronized false
            if (dataKey == null) return@synchronized false
            val master = crypto.deriveMasterKey(password, currentMeta.salt)
            val verified = crypto.unwrapDataKey(master, currentMeta.wrappedDataKey)
            master.bytes.fill(0)
            if (verified == null) return@synchronized false
            verified.bytes.fill(0) // only needed for verification — don't keep the unwrapped key in memory
            true
        } finally {
            password.fill(' ')
        }
    }

    private fun requireUnlocked(): DataKey =
        dataKey ?: throw IllegalStateException("vault is locked")

    /** [meta] of the open session; throws if the "unlocked ⇒ meta present" invariant is broken. */
    private fun session(): VaultMeta = meta ?: error("unlocked vault has no metadata")

    // A newer record carries its own counter. Retire the local floor in the same disk write.
    private fun commitWithVersions(
        updated: List<VaultRecord>,
        versions: Map<String, LibraryVersion>,
        written: List<String>,
    ) {
        if (written.isEmpty()) return
        val current = session()
        val next = if (written.none { it in versions }) current
        else current.withVersions(versions - written, crypto, requireUnlocked())
        commit(next, updated)
    }

    /** Persist-then-commit: atomically write the snapshot and update the record cache only after success. */
    private fun commit(meta: VaultMeta, updated: List<VaultRecord>) {
        writeFile(meta, updated) // on failure the cache is untouched
        this.meta = meta
        replaceRecords(updated)
    }

    private fun replaceRecords(updated: List<VaultRecord>) {
        records = IndexedVaultRecords(updated)
        // The normal index keeps the first row. Inspect duplicates only in a malformed catalog.
        duplicateIds = if (records.positions.size == updated.size) emptySet() else buildSet {
            updated.forEachIndexed { index, row -> if (records.indexOfId(row.id) != index) add(row.id) }
        }
        catalogRevision.incrementAndGet()
    }

    private fun writeFile(meta: VaultMeta, records: List<VaultRecord>) {
        fileCodec.write(meta, records, unknownRecords.entries)
    }

    /** Assigns a parsed file snapshot to the session fields (shared by [unlock]/[unlockWithDataKey]). */
    private fun adoptBody(body: ParsedVaultBody) {
        meta = body.meta
        replaceRecords(body.records)
        unknownRecords = UnknownVaultRecords(body.unknown)
    }

    /**
     * Decrypts a record's blob against the metadata it claims ([recordAad]). Legacy blobs (sealed
     * under the pre-metadata-binding AAD) are NOT accepted here: they're upgraded once on unlock
     * ([migrateLegacyRecords]), so by the time any read or merge happens every readable blob is
     * bound to its metadata. `null` means the blob doesn't authenticate under the current AAD.
     */
    private fun openRecord(key: DataKey, record: VaultRecord): ByteArray? =
        crypto.open(key, record.blob, recordAad(record))

    /** True when [record]'s blob authenticates; the decrypted copy is wiped immediately. */
    private fun authenticates(key: DataKey, record: VaultRecord): Boolean {
        val plaintext = openRecord(key, record) ?: return false
        plaintext.fill(0)
        return true
    }

    /**
     * One-time upgrade of records still sealed under the legacy `id‖type` AAD to the
     * metadata-binding AAD ([recordAad]). Runs on unlock; gated by [VaultMeta.formatVersion] so it
     * scans records only the first time a pre-0.1.3 vault is opened, then records the bump.
     *
     * Each legacy blob is re-sealed with its version bumped by one (a legacy tombstone re-sealed
     * with an empty payload, dropping the deleted secret it used to carry) so the migrated record
     * wins LWW and overwrites the server's legacy copy on the next sync — after which replaying the
     * old blob with a tampered version/deleted no longer authenticates anywhere. Blobs unreadable
     * under the current key (e.g. adoptDataKey leftovers) are left untouched: a newer readable copy
     * may still arrive via sync, and we can't re-seal what we can't decrypt.
     */
    private fun migrateLegacyRecords() {
        val currentMeta = meta ?: return
        if (currentMeta.formatVersion >= FORMAT_VERSION) return // already metadata-bound
        val key = requireUnlocked()
        val migrated = records.map { record ->
            if (crypto.open(key, record.blob, recordAad(record)) != null) return@map record // already v2
            val plaintext = crypto.open(key, record.blob, legacyRecordAad(record.id, record.type))
                ?: return@map record // unreadable under this key — not ours to migrate
            val version = record.version + 1
            val at = now()
            val payload = if (record.deleted) ByteArray(0) else plaintext
            val blob = crypto.seal(key, payload, recordAad(record.id, record.type, version, deviceId, record.deleted, at))
            plaintext.fill(0) // wipe the decrypted secret (including a legacy tombstone's leftover payload)
            record.copy(version = version, updatedAt = at, deviceId = deviceId, blob = blob)
        }
        val newMeta = currentMeta.copy(formatVersion = FORMAT_VERSION)
        // Best-effort persist: a failed write (e.g. disk full) must not make unlock throw or leave
        // the re-sealed records only half-applied. Adopt them in memory regardless so this session
        // reads them; on persist failure the on-disk formatVersion stays 1, so migration simply
        // re-runs on the next unlock (re-sealing is idempotent — a v2 blob is left untouched).
        val persisted = runCatching { writeFile(newMeta, migrated) }.isSuccess
        replaceRecords(migrated)
        if (persisted) meta = newMeta
    }

    /** A single atomic rewrite, retried on the next unlock if storage is unavailable. */
    private fun migratePrivateAddresses() {
        if (records.none { it.hasLegacyAddress() }) return
        val key = requireUnlocked()
        val byId = records.filterNot { it.hasLegacyAddress() }.associateByTo(linkedMapOf()) { it.id }
        for (record in records.filter { it.hasLegacyAddress() }) {
            val updated = record.withPrivateAddress(crypto, key)
            val existing = updated?.let { byId[it.id] }
            when {
                updated == null || retypes(existing, updated) -> byId[record.id] = record
                existing == null || !authenticates(key, existing) || outranks(existing, updated) ->
                    byId[updated.id] = updated
            }
        }
        val migrated = byId.values.toList()
        runCatching { writeFile(session(), migrated) }
        replaceRecords(migrated)
    }

    private fun keyCheckFor(key: DataKey): ByteArray = crypto.seal(key, ByteArray(0), KEY_CHECK_AAD)

    private fun opensKeyCheck(key: DataKey, check: ByteArray): Boolean =
        crypto.open(key, check, KEY_CHECK_AAD) != null

    /**
     * Writes [VaultMeta.keyCheck] into a file that predates it, once a password unlock has proved the
     * key. Best-effort like [migrateLegacyRecords]: a failed write only means the next password unlock
     * tries again, and until then a key from outside is taken unchecked, as it always was.
     */
    private fun recordKeyCheck() {
        val currentMeta = meta ?: return
        if (currentMeta.keyCheck != null) return
        val withCheck = currentMeta.copy(keyCheck = keyCheckFor(requireUnlocked()))
        if (runCatching { writeFile(withCheck, records.toList()) }.isSuccess) meta = withCheck
    }

    private companion object {
        val KEY_CHECK_AAD = "skerry.vault.key-check.v1".encodeToByteArray()

        // 2: records bound to their metadata via [recordAad]. 1: legacy `id‖type` AAD (pre-0.1.3),
        // upgraded in place by [migrateLegacyRecords] on the first unlock.
        const val FORMAT_VERSION = 2
    }
}

/** Unit Separator (U+001F) between AAD fields. Explicit escape — control byte 0x1F. */
private const val AAD_SEP = "\u001F"

/**
 * Record AAD, format 2: binds the blob to ALL plaintext metadata (`2‖id‖type‖version‖deviceId‖
 * deleted‖updatedAt`, [AAD_SEP]-separated), so a sync server can't replay an old genuine
 * ciphertext under a bumped version, flip `deleted`, or move a blob between slots — the AEAD tag
 * check fails ([FileVault.mergeRemote] rejects such records). Unambiguous without escaping:
 * honest fields never contain U+001F, so the serialized string has exactly six separators and a
 * forged tuple with embedded separators can't collide with a genuine one. `internal` for tests.
 */
internal fun recordAad(
    id: String,
    type: RecordType,
    version: Long,
    deviceId: String,
    deleted: Boolean,
    updatedAt: String,
): ByteArray =
    "2$AAD_SEP$id$AAD_SEP${type.name}$AAD_SEP$version$AAD_SEP$deviceId$AAD_SEP${if (deleted) "1" else "0"}$AAD_SEP$updatedAt"
        .encodeToByteArray()

/** [recordAad] for the metadata an existing record claims. */
internal fun recordAad(record: VaultRecord): ByteArray =
    recordAad(record.id, record.type, record.version, record.deviceId, record.deleted, record.updatedAt)

/**
 * Legacy record AAD (pre-0.1.3): `id` + [AAD_SEP] + `type.name` — metadata wasn't covered, so a
 * blob sealed under it could be replayed with a tampered version/deleted. Used ONLY to decrypt such
 * blobs once during [FileVault.migrateLegacyRecords], which re-seals them under [recordAad]; never
 * used for sealing, and NOT accepted on read or merge (a legacy blob arriving from the server is
 * treated as tampering). `internal` for tests.
 */
internal fun legacyRecordAad(id: String, type: RecordType): ByteArray =
    "$id$AAD_SEP${type.name}".encodeToByteArray()
