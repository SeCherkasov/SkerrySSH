package app.skerry.shared.sync

import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SyncSettingsPrivacyTest {
    @Test
    fun `missing policy preserves defaults and both explicit choices survive recovery`() {
        val vault = FakeVault()
        val store = SyncSettingsStore(vault)
        assertEquals(SyncSettings(), store.load())
        for (settings in listOf(SyncSettings(false, false), SyncSettings(false, true), SyncSettings(true, false))) {
            vault.put(SyncSettingsStore.SETTINGS_ID, RecordType.SETTINGS, "bad".encodeToByteArray())
            assertFailsWith<SyncSettingsUnreadableException> { store.load() }
            store.save(settings)
            assertEquals(settings, store.load())
        }
    }

    @Test
    fun `tombstoned or mistyped policy cannot silently re-enable sync`() {
        val deleted = FakeVault()
        val store = SyncSettingsStore(deleted)
        store.save(SyncSettings(false, false))
        deleted.remove(SyncSettingsStore.SETTINGS_ID)
        assertFailsWith<SyncSettingsUnreadableException> { store.load() }
        store.save(SyncSettings(false, false))
        assertEquals(SyncSettings(false, false), store.load())

        val mistyped = FakeVault()
        mistyped.put(SyncSettingsStore.SETTINGS_ID, RecordType.HOST, "{}".encodeToByteArray())
        assertFailsWith<SyncSettingsUnreadableException> { SyncSettingsStore(mistyped).load() }
    }

    @Test
    fun `policy reads preserve cancellation and identify IO failures`() {
        val delegate = FakeVault()
        SyncSettingsStore(delegate).save(SyncSettings(false, false))
        val ioFailure = object : Vault by delegate {
            override fun openPayload(id: String): ByteArray = error("read failed")
        }
        assertFailsWith<SyncSettingsUnreadableException> { SyncSettingsStore(ioFailure).load() }
        val cancelled = object : Vault by delegate {
            override fun openPayload(id: String): ByteArray = throw CancellationException("cancelled")
        }
        assertFailsWith<CancellationException> { SyncSettingsStore(cancelled).load() }
    }
}
