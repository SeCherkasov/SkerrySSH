package app.skerry.shared.sync

import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PolicyCollisionTest {
    @Test
    fun explicitRecoveryDoesNotRetypeAnotherStoresRecord() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val vault = FileVault("/vault".toPath(), crypto, "device", FakeFileSystem(), now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val id = SyncSettingsStore.SETTINGS_ID
        val unrelated = "unrelated".encodeToByteArray()
        vault.put(id, RecordType.HOST, unrelated)
        val store = SyncSettingsStore(vault)
        assertFailsWith<SyncSettingsUnreadableException> { store.load() }
        val choices = SyncSettings(syncHosts = false, syncSnippets = false)
        store.save(choices)
        assertEquals(choices, store.load())
        assertContentEquals(unrelated, vault.openPayload(id))
        vault.remove(id)
        vault.compact(listOf(id))
        assertEquals(choices, store.load())
        val updated = choices.copy(syncSnippets = true)
        store.save(updated)
        assertEquals(updated, store.load())
    }
}
