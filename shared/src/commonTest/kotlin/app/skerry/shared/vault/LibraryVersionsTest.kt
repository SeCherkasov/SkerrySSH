package app.skerry.shared.vault

import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryVersionsTest {
    @Test
    fun updatingExistingHistoryDoesNotReopenCompactedVersions() = runTest {
        initializeVaultCrypto()
        val delegate = IonspinVaultCrypto()
        var opens = 0
        val crypto = object : VaultCrypto by delegate {
            override fun open(dataKey: DataKey, ciphertext: ByteArray, associatedData: ByteArray): ByteArray? {
                opens++
                return delegate.open(dataKey, ciphertext, associatedData)
            }
        }
        val vault = FileVault("/local.json".toPath(), crypto, "a", fileSystem = FakeFileSystem(), now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        vault.put("secret", RecordType.CREDENTIAL, byteArrayOf(1))
        vault.remove("secret")
        vault.compact(listOf("secret"))
        vault.put("commands", RecordType.TERMINAL_HISTORY, byteArrayOf(2))
        opens = 0
        vault.put("commands", RecordType.TERMINAL_HISTORY, byteArrayOf(3))
        assertEquals(0, opens)
        assertTrue(vault.records().single().version == 2L)
        vault.put("secret", RecordType.CREDENTIAL, byteArrayOf(4))
        assertEquals(3L, vault.records().single { it.id == "secret" }.version)
    }

    @Test
    fun mergeIgnoresPreDeletionReplayAndConsumesFloorAfterPeerRestore() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/peer.json".toPath()
        val peer = FileVault(path, crypto, "b", fileSystem = fs, now = { "now" })
        val origin = FileVault("/origin.json".toPath(), crypto, "a", fileSystem = fs, now = { "now" })
        origin.createWithDataKey(crypto.newDataKey())
        peer.createWithDataKey(checkNotNull(origin.exportDataKey()))
        val host = VaultWrite("host", RecordType.HOST, byteArrayOf(42))
        origin.putAll(listOf(host))
        val stale = origin.records()
        origin.remove(host.id)
        peer.mergeRemote(origin.records())
        peer.compact(listOf(host.id))
        assertTrue(peer.mergeRemote(stale).applied.isEmpty())
        assertNull(peer.openPayload(host.id))
        origin.putAll(listOf(host))
        assertEquals(1, peer.mergeRemote(origin.records()).applied.size)
        assertNull(VaultFileCodec(path, fs) {}.read().meta.compactedLibrary)
    }

    @Test
    fun onlyAuthenticatedDeletionsSetFloors() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        fun record(type: RecordType, deleted: Boolean = true): VaultRecord {
            val aad = recordAad(type.name, type, 3L, "a", deleted, "now")
            return VaultRecord(type.name, type, 3L, "now", "a", deleted, crypto.seal(key, byteArrayOf(), aad))
        }
        val forged = record(RecordType.TUNNEL).copy(version = Long.MAX_VALUE)
        val meta = VaultMeta(2, byteArrayOf(), byteArrayOf()).rememberDeletions(
            listOf(
                forged, record(RecordType.TRASH, deleted = false), record(RecordType.HOST),
                record(RecordType.CREDENTIAL), record(RecordType.TRUSTED_CA), record(RecordType.TERMINAL_HISTORY),
            ), crypto, key,
        )
        val versions = meta.libraryVersions(crypto, key)
        assertEquals(setOf("HOST", "CREDENTIAL", "TRUSTED_CA"), versions.keys)
        for ((id, floor) in versions) {
            assertEquals(id, floor.type.name)
            assertEquals(3L, floor.version)
            assertEquals("a", floor.deviceId)
        }
        val box = checkNotNull(meta.compactedLibrary)
        box[0] = box[0].inc()
        assertFailsWith<IllegalStateException> { meta.libraryVersions(crypto, key) }
    }

    @Test
    fun oldHistoryOfAnEarlierTypeCannotDisplaceACompactedDeletion() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val vault = FileVault("/reuse.json".toPath(), crypto, "local", FakeFileSystem(), now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        vault.put("id", RecordType.TEAM_PEER, byteArrayOf(1))
        val pin = vault.records().single()
        vault.remove("id")
        vault.compact(listOf("id"))
        // Single writes may reuse an id after physical compaction. Its LWW clock still advances.
        vault.put("id", RecordType.TEAM, byteArrayOf(2))
        val team = vault.records().single()
        assertEquals(3L, team.version)
        vault.remove("id")
        vault.compact(listOf("id"))
        assertTrue(vault.mergeRemote(listOf(pin, team)).applied.isEmpty())
        assertTrue(vault.records().isEmpty())
    }

    @Test
    fun compactedSecretsPinsAndSettingsResistOldHistoryButAllowNewWrites() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/sensitive.json".toPath()
        val vault = FileVault(path, crypto, "local", fs, now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val types = listOf(
            RecordType.CREDENTIAL, RecordType.TRUSTED_CA, RecordType.IDENTITY, RecordType.TEAM,
            RecordType.TEAM_IDENTITY, RecordType.TEAM_PEER, RecordType.SETTINGS,
        )
        for (type in types) vault.put(type.name, type, byteArrayOf(1))
        val live = vault.records()
        for (record in live) vault.remove(record.id)
        val deleted = vault.records()
        vault.compact(deleted.map { it.id })
        val key = checkNotNull(vault.exportDataKey())
        vault.lock()
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        assertTrue(vault.records().isEmpty())
        val forged = live.map { it.copy(version = 3L) }
        val result = vault.mergeRemote(live + deleted + forged)
        assertTrue(result.applied.isEmpty())
        assertEquals(forged, result.rejected)
        for (type in types) vault.put(type.name, type, byteArrayOf(2))
        assertEquals(types.size, vault.records().size)
        assertTrue(vault.records().all { it.version == 3L })
        assertNull(VaultFileCodec(path, fs) {}.read().meta.compactedLibrary)
        assertTrue(vault.mergeRemote(deleted).applied.isEmpty())
    }

    @Test
    fun trashRestoreBeatsTheLatestDeletionAndPurgeBlocksBothReplays() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/trash.json".toPath()
        val vault = FileVault(path, crypto, "local", fs, now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val trash = TrashStore(vault, now = { 1_000L })
        val store = CredentialStore(vault, trash)
        val secret = Credential("password", "Login", CredentialSecret.Password("test"))
        store.put(secret)
        store.remove(secret.id)
        val snapshot = trash.entries().single().recordId
        // The snapshot still names v1, but a peer may already have restored and removed v3.
        CredentialStore(vault).apply {
            put(secret)
            remove(secret.id)
        }
        vault.compact(listOf(secret.id))
        assertTrue(trash.restore(snapshot))
        assertEquals(5L, vault.records().single { it.id == secret.id }.version)
        assertEquals(secret, store.get(secret.id))
        assertNull(VaultFileCodec(path, fs) {}.read().meta.compactedLibrary)

        vault.compact(listOf(snapshot))
        val oldSecret = vault.records().single()
        store.remove(secret.id)
        val oldTrash = vault.records().single { it.id == snapshot }
        assertEquals(3L, oldTrash.version)
        trash.emptyAll()
        vault.compact(listOf(snapshot, secret.id))
        val key = checkNotNull(vault.exportDataKey())
        vault.lock()
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        assertTrue(vault.records().isEmpty())
        assertTrue(vault.mergeRemote(listOf(oldSecret, oldTrash)).applied.isEmpty())
        assertTrue(trash.entries().isEmpty())
        assertFalse(trash.restore(snapshot))
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun versionIsPrivateSurvivesRekeyAndIsConsumedOnlyAfterSuccessfulRestore() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/config.json".toPath()
        val v = FileVault(path, crypto, "a", fileSystem = fs, now = { "2026-12-12T00:00:00Z" })
        v.createWithDataKey(crypto.newDataKey())
        val host = VaultWrite("private-host-id", RecordType.HOST, byteArrayOf(1))
        v.putAll(listOf(host))
        v.remove(host.id)
        v.compact(listOf(host.id))
        assertFalse(fs.read(path) { readUtf8() }.contains(host.id))
        assertTrue(v.rekeyRecords(crypto.newDataKey()))
        assertFailsWith<IllegalArgumentException> {
            v.putAll(listOf(VaultWrite(host.id, RecordType.RUNBOOK, byteArrayOf(2))))
        }
        assertTrue(v.records().isEmpty())
        v.putAll(listOf(host))
        assertEquals(3L, v.records().single().version)
        assertNull(VaultFileCodec(path, fs) {}.read().meta.compactedLibrary)
    }
}
