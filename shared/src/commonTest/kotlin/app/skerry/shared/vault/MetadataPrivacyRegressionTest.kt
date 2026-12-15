package app.skerry.shared.vault

import app.skerry.shared.ssh.KnownHost
import app.skerry.shared.ssh.VaultKnownHostsStore
import app.skerry.shared.terminal.VaultTerminalHistoryStore
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MetadataPrivacyRegressionTest {
    private val fs = FakeFileSystem()
    private val crypto = IonspinVaultCrypto()
    private val host = KnownHost("private.example", 22, "ssh-ed25519", "test-fingerprint", "")
    private val history = "SSH|operator@private.example:22"

    private fun vault(name: String) = FileVault("/$name".toPath(), crypto, name, fs, now = { "now" })

    @Test
    fun `private labels are absent from the file and stable only within one vault`() = runTest {
        initializeVaultCrypto()
        val a = vault("one")
        a.createWithDataKey(crypto.newDataKey())
        val b = vault("two")
        b.createWithDataKey(checkNotNull(a.exportDataKey()))
        val other = vault("other")
        other.createWithDataKey(crypto.newDataKey())
        for (v in listOf(a, b, other)) {
            VaultKnownHostsStore(v).add(host)
            VaultTerminalHistoryStore(v).save(history, listOf("private-command"))
        }
        val text = fs.read("/one".toPath()) { readUtf8() }
        assertFalse("private.example" in text || "operator" in text || "private-command" in text)
        assertEquals(a.records().map { it.id }, b.records().map { it.id })
        assertNotEquals(a.records().map { it.id }, other.records().map { it.id })
        assertEquals(listOf("private-command"), VaultTerminalHistoryStore(a).load(history))
        VaultKnownHostsStore(b).remove(host.host, host.port, host.keyType)
        a.mergeRemote(b.records().filter { it.type == RecordType.KNOWN_HOST })
        assertTrue(VaultKnownHostsStore(a).all().isEmpty())
    }
}
