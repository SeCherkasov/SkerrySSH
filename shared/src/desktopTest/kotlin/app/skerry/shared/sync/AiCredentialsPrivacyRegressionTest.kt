package app.skerry.shared.sync

import app.skerry.shared.ai.AiSettings
import app.skerry.shared.ai.AiSettingsStore
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AiCredentialsPrivacyRegressionTest {
    private val password = "correct horse battery staple"
    private val session = SyncSession("acct", "access", "refresh")
    private val localSettings = AiSettings(apiKey = "local-secret", baseUrl = "https://local.example/v1")

    private fun newVault(deviceId: String): FileVault = FileVault(
        path = Files.createTempDirectory("skerry-ai-privacy-$deviceId").resolve("vault.json").toString().toPath(),
        crypto = IonspinVaultCrypto(),
        deviceId = deviceId,
        fileSystem = FileSystem.SYSTEM,
        now = { "2026-12-15T00:00:00Z" },
    ).also { it.create(password.toCharArray()) }

    private fun engine(client: SyncClient, vault: Vault) = SyncEngine(
        client, vault, deviceLocal = DeviceLocalRecords(vault),
    )

    @Test
    fun `AI endpoint and key never leave the device while ordinary settings sync`() = runBlocking {
        initializeVaultCrypto()
        val vault = newVault("local")
        AiSettingsStore(vault).save(localSettings)
        vault.put("other.settings", RecordType.SETTINGS, "{}".encodeToByteArray())
        val client = FakeSyncClient()

        engine(client, vault).sync(session)

        assertFalse(client.pushed.any { it.id == AiSettingsStore.SETTINGS_ID }, "AI configuration must remain local")
        assertTrue(client.pushed.any { it.id == "other.settings" }, "the exclusion must match the AI singleton exactly")
        assertEquals(localSettings, AiSettingsStore(vault).load())
    }

    @Test
    fun `older device cannot replace local credentials or bind them to another endpoint`() = runBlocking {
        initializeVaultCrypto()
        val source = newVault("older")
        val sourceStore = AiSettingsStore(source)
        sourceStore.save(AiSettings(apiKey = "remote-secret", baseUrl = "https://other.example/v1"))
        sourceStore.save(sourceStore.load().copy(model = "remote-model"))
        val receiver = newVault("local")
        assertTrue(receiver.adoptDataKey(source.exportDataKey()!!, password.toCharArray()))
        AiSettingsStore(receiver).save(localSettings)
        val before = receiver.records().single { it.id == AiSettingsStore.SETTINGS_ID }
        val client = FakeSyncClient(source.records().map { it.toRemote() })

        engine(client, receiver).sync(session)

        assertEquals(localSettings, AiSettingsStore(receiver).load(), "incoming AI settings must never change this device's endpoint or secret")
        assertEquals(before, receiver.records().single { it.id == AiSettingsStore.SETTINGS_ID })
        assertFalse(client.pushed.any { it.id == AiSettingsStore.SETTINGS_ID })
    }

    @Test
    fun `fresh device does not import historical cloud credentials`() = runBlocking {
        initializeVaultCrypto()
        val source = newVault("older")
        AiSettingsStore(source).save(localSettings)
        val receiver = newVault("fresh")
        assertTrue(receiver.adoptDataKey(source.exportDataKey()!!, password.toCharArray()))

        engine(FakeSyncClient(source.records().map { it.toRemote() }), receiver).sync(session)

        assertEquals(AiSettings(), AiSettingsStore(receiver).load())
        assertFalse(receiver.records().any { it.id == AiSettingsStore.SETTINGS_ID })
    }

    @Test
    fun `reconcile keeps the AI singleton including an existing local credential`() = runBlocking {
        initializeVaultCrypto()
        val vault = newVault("local")
        AiSettingsStore(vault).save(localSettings)
        vault.put("other.settings", RecordType.SETTINGS, "{}".encodeToByteArray())

        vault.clearRecords(setOf(RecordType.SETTINGS), keep = DeviceLocalRecords(vault)::survivesClear)

        assertEquals(localSettings, AiSettingsStore(vault).load())
        assertFalse(vault.records().any { it.id == "other.settings" })
    }

    @Test
    fun `historical AI tombstones cannot delete a local credential`() = runBlocking {
        initializeVaultCrypto()
        val source = newVault("older")
        AiSettingsStore(source).save(localSettings)
        source.remove(AiSettingsStore.SETTINGS_ID)
        val receiver = newVault("local")
        assertTrue(receiver.adoptDataKey(source.exportDataKey()!!, password.toCharArray()))
        AiSettingsStore(receiver).save(localSettings)

        engine(FakeSyncClient(source.records().map { it.toRemote() }), receiver).sync(session)

        assertEquals(localSettings, AiSettingsStore(receiver).load())
    }
}
