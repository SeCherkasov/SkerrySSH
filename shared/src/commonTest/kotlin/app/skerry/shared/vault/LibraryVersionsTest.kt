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
    fun onlyAuthenticatedLibraryDeletionsSetFloors() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        fun deletion(type: RecordType): VaultRecord {
            val aad = recordAad(type.name, type, 3L, "a", true, "now")
            return VaultRecord(type.name, type, 3L, "now", "a", true, crypto.seal(key, byteArrayOf(), aad))
        }
        val forged = deletion(RecordType.TUNNEL).copy(version = Long.MAX_VALUE)
        val meta = VaultMeta(2, byteArrayOf(), byteArrayOf()).rememberDeletions(
            listOf(forged, deletion(RecordType.HOST), deletion(RecordType.CREDENTIAL)), crypto, key,
        )
        val versions = meta.libraryVersions(crypto, key)
        assertEquals(setOf("HOST"), versions.keys)
        assertEquals(3L, versions.getValue("HOST").version)
        val box = checkNotNull(meta.compactedLibrary)
        box[0] = box[0].inc()
        assertFailsWith<IllegalStateException> { meta.libraryVersions(crypto, key) }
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
