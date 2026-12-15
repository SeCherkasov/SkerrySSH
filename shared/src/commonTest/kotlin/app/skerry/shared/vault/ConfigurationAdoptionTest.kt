package app.skerry.shared.vault

import app.skerry.shared.ai.AiSettings
import app.skerry.shared.ai.AiSettingsStore
import app.skerry.shared.sync.DeviceLocalRecords
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConfigurationAdoptionTest {
    @Test
    fun localProviderSurvivesAccountKeyAdoptionAndFailedWrite() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val fs = FakeFileSystem()
        val path = "/vault".toPath()
        var reject = false
        val vault = FileVault(path, crypto, "device", fs, harden = { check(!reject) }, now = { "now" })
        vault.createWithDataKey(crypto.newDataKey())
        val config = AiSettings(apiKey = "fixture-only", baseUrl = "https://provider.example/v1")
        val store = AiSettingsStore(vault)
        store.save(config)
        val before = fs.read(path) { readByteString() }
        reject = true
        assertFailsWith<IllegalStateException> {
            vault.adoptDataKey(crypto.newDataKey(), "account".toCharArray())
        }
        assertEquals(before, fs.read(path) { readByteString() })
        assertEquals(config, store.load())
        reject = false
        assertTrue(vault.adoptDataKey(crypto.newDataKey(), "account".toCharArray()))
        assertEquals(config, store.load())
        vault.lock()
        assertEquals(UnlockResult.Success, vault.unlock("account".toCharArray()))
        assertEquals(config, store.load())
        assertTrue(DeviceLocalRecords(vault).blocksOutgoing(vault.records().single()))
    }
}
