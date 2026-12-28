package app.skerry.shared.sync

import app.skerry.shared.ssh.TrustedCa
import app.skerry.shared.ssh.VaultTrustedCaStore
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncTrustRecoveryTest {
    @Test
    fun manualRecoveryCannotRestoreADeletedAuthority() = checkRecovery(manual = true)

    @Test
    fun cursorRollbackCannotRestoreADeletedAuthority() = checkRecovery(manual = false)

    private fun checkRecovery(manual: Boolean) = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        fun open() = FileVault("/local.json".toPath(), crypto, "local", fs, now = { "now" })
        val original = open()
        original.createWithDataKey(crypto.newDataKey())
        val ca = TrustedCa("authority", "*.test", "ssh-ed25519", "key", "fingerprint")
        val trust = VaultTrustedCaStore(original)
        trust.put(ca)
        assertEquals(listOf(ca), trust.all())
        val old = original.records().single().toRemote()
        trust.remove(ca.id)
        original.compact(listOf(old.id))
        val key = checkNotNull(original.exportDataKey())
        original.lock()

        val vault = open()
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        val starts = mutableListOf<Long>()
        val server = object : FakeSyncClient() {
            override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                starts += since
                return RecordPage(if (since == 0L) listOf(old) else emptyList(), 1L)
            }
        }
        val state = InMemorySyncStateStore().apply { setCursor("account", 7L) }
        val engine = SyncEngine(server, vault, state)
        engine.sync(SyncSession("account", "token", "refresh"), recoveryGeneration = if (manual) 1L else 0L)
        assertEquals(if (manual) 0L else 7L, starts.first())
        assertTrue(0L in starts)
        assertEquals(emptyList(), VaultTrustedCaStore(vault).allOrNull())
        vault.lock()
    }
}
