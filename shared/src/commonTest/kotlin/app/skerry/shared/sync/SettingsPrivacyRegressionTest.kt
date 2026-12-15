package app.skerry.shared.sync

import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.RecordType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class SettingsPrivacyRegressionTest {
    @Test
    fun `an existing unreadable policy must stop sync instead of enabling every category`() {
        val vault = FakeVault()
        val store = SyncSettingsStore(vault)
        assertEquals(SyncSettings(), store.load())
        store.save(SyncSettings(syncHosts = false))
        vault.unreadable += SyncSettingsStore.SETTINGS_ID
        assertFails { store.load() }
        vault.unreadable.clear()
        vault.put(SyncSettingsStore.SETTINGS_ID, RecordType.SETTINGS, "incomplete".encodeToByteArray())
        assertFails { store.load() }
        store.save(SyncSettings(syncSnippets = false))
        assertEquals(SyncSettings(syncSnippets = false), store.load())
    }
}
