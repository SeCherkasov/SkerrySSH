package app.skerry.shared.vault

import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigBatchTest {
    @Test
    fun restoredSnapshotOutranksCompactedServerDeletionsAfterRestart() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        fun client(name: String) = FileVault("/$name".toPath(), crypto, name, fileSystem = fs, now = { "2026-12-12T00:00:00Z" })
        val a = client("a")
        a.createWithDataKey(crypto.newDataKey())
        val peer = client("z")
        peer.createWithDataKey(checkNotNull(a.exportDataKey()))
        val writes = listOf(RecordType.HOST, RecordType.TUNNEL, RecordType.RUNBOOK, RecordType.SNIPPET)
            .map { VaultWrite(it.name, it, byteArrayOf(42)) }
        a.putAll(writes)
        a.putAll(writes.take(1))
        a.putAll(writes.map { VaultWrite(it.id, it.type, byteArrayOf(), deleted = true) })
        peer.mergeRemote(a.records())
        a.compact(writes.map { it.id })
        assertTrue(a.records().isEmpty())
        a.lock()
        val restored = client("a")
        assertEquals(UnlockResult.Success, restored.unlockWithDataKey(checkNotNull(peer.exportDataKey())))
        restored.putAll(writes)
        assertEquals(writes.size, peer.mergeRemote(restored.records()).applied.size)
        writes.forEach { assertContentEquals(it.payload, peer.openPayload(it.id)) }
    }

    @Test
    fun mixedBatchCommitsAuthenticatedTombstonesAndUpsertsTogether() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val v = FileVault("/config.json".toPath(), crypto, "device", fileSystem = FakeFileSystem(), now = { "2026-12-12T00:00:00Z" })
        v.createWithDataKey(crypto.newDataKey())
        v.put("a", RecordType.HOST, byteArrayOf(1))
        val remove = VaultWrite("a", RecordType.HOST, byteArrayOf(), deleted = true)
        val add = VaultWrite("b", RecordType.SNIPPET, byteArrayOf(2))
        val revision = v.revision
        assertFailsWith<IllegalArgumentException> {
            v.putAll(listOf(remove, add, VaultWrite("a", RecordType.TUNNEL, byteArrayOf())))
        }
        assertEquals(revision, v.revision)
        assertContentEquals(byteArrayOf(1), v.openPayload("a"))
        assertNull(v.openPayload("b"))
        v.putAll(listOf(remove, add))
        assertEquals(revision + 1, v.revision)
        val deleted = v.records().single { it.id == "a" }
        assertTrue(deleted.deleted)
        assertEquals(2L, deleted.version)
        assertNull(v.openPayload("a"))
        assertTrue(v.mergeRemote(listOf(deleted)).rejected.isEmpty())
        assertContentEquals(byteArrayOf(2), v.openPayload("b"))
    }
}
