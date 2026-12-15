package app.skerry.shared.vault

import app.skerry.shared.ssh.KnownHost
import app.skerry.shared.ssh.VaultKnownHostsStore
import app.skerry.shared.terminal.VaultTerminalHistoryStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivateAddressMigrationTest {
    @Test
    fun legacyAddressesConvergeWithUpdatesAndCannotUndoDeletion() = runTest {
        initializeVaultCrypto()
        val fs = FakeFileSystem()
        val crypto = IonspinVaultCrypto()
        val path = "/old".toPath()
        val vault = FileVault(path, crypto, "a", fs, now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val host = KnownHost("old.example", 22, "ssh-ed25519", "fp", "")
        val oldId = "old.example\u001F22\u001Fssh-ed25519"
        vault.put(oldId, RecordType.KNOWN_HOST, Json.encodeToString(host).encodeToByteArray())
        val old = vault.records().single()
        vault.put("termhist:old.example", RecordType.TERMINAL_HISTORY, """{"key":"old.example","commands":["pwd"]}""".encodeToByteArray())
        val key = checkNotNull(vault.exportDataKey())
        vault.lock()
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        assertFalse("old.example" in fs.read(path) { readUtf8() })
        assertTrue(vault.records().all { it.id.length == 64 }) // Fits the existing server column.
        assertEquals(listOf("pwd"), VaultTerminalHistoryStore(vault).load("old.example"))
        val pins = VaultKnownHostsStore(vault)
        assertEquals(listOf(host), pins.all())
        pins.replace(host.copy(fingerprint = "updated"))
        assertTrue(vault.mergeRemote(listOf(old)).applied.isEmpty())
        assertEquals("updated", pins.all().single().fingerprint)
        pins.remove(host.host, host.port, host.keyType)
        vault.compact(vault.records().map { it.id })
        val next = checkNotNull(vault.exportDataKey())
        vault.lock()
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(next))
        assertTrue(vault.mergeRemote(listOf(old)).applied.isEmpty())
        assertEquals(listOf(old.copy(version = 100)), vault.mergeRemote(listOf(old.copy(version = 100))).rejected)
        assertTrue(pins.all().isEmpty())
    }
}
