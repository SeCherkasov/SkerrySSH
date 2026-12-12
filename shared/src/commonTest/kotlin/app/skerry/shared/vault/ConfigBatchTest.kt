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
