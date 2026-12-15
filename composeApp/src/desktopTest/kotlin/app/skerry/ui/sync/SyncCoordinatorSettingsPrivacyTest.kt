package app.skerry.ui.sync

import app.skerry.shared.sync.SyncSettings
import app.skerry.shared.sync.RemoteRecord
import app.skerry.shared.sync.SyncSettingsStore
import app.skerry.shared.sync.SyncSettingsUnreadableException
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SyncCoordinatorSettingsPrivacyTest {
    @Test
    fun `reactivation cannot erase an unreadable policy before checking privacy choices`() = runBlocking {
        initializeVaultCrypto()
        val directory = Files.createTempDirectory("skerry-settings-reactivation")
        val crypto = IonspinVaultCrypto()
        val password = "settings privacy test"
        val account = "settings-user"
        val vault = FileVault(directory.resolve("vault.json").toString().toPath(), crypto, "device",
            FileSystem.SYSTEM, now = { "2026-12-15T00:00:00Z" })
        vault.create(password.toCharArray())
        vault.put("private-host", RecordType.HOST, "{}".encodeToByteArray())
        vault.put(SyncSettingsStore.SETTINGS_ID, RecordType.SETTINGS, "bad json".encodeToByteArray())
        vault.put("private-snippet", RecordType.SNIPPET, "{}".encodeToByteArray())
        val incoming = vault.records().filter { it.type != RecordType.SETTINGS }.map {
            RemoteRecord(it.id, it.type.name, it.version, it.updatedAt, it.deviceId, it.deleted, it.blob)
        }
        val client = ReactivatingClient(wrapOwnKey(vault, crypto, password, account), reactivated = true, serves = incoming)
        val sut = SyncCoordinator(clientFactory = { client }, crypto = crypto, vault = vault)
        try {
            sut.connect("https://sync.test", account, password.toCharArray())
            sut.status.awaitStatus("reactivation to pause on its unreadable policy") {
                it == SyncStatus.Failed(SyncFailureReason.SyncSettingsUnreadable)
            }
            assertTrue(vault.records().any { it.id == "private-host" })
            assertFailsWith<SyncSettingsUnreadableException> { SyncSettingsStore(vault).load() }
            assertTrue(client.pushed.isEmpty())

            val choices = SyncSettings(syncHosts = false, syncSnippets = false)
            sut.setSyncSettings(choices)
            awaitSync("explicit recovery choices to save before rebuilding") {
                while (runCatching { SyncSettingsStore(vault).load() }.getOrNull() != choices) delay(20)
            }
            sut.status.awaitStatus("saved recovery choices to clear the stale unreadable-policy error") {
                it is SyncStatus.Configured
            }
            sut.connect("https://sync.test", account, password.toCharArray())
            sut.status.awaitStatus("the owed rebuild to honor the recovered choices") { it is SyncStatus.Online }
            assertEquals(choices, SyncSettingsStore(vault).load())
            assertFalse(vault.records().any { it.id == "private-host" || it.id == "private-snippet" })
            assertEquals(setOf(RecordType.SETTINGS.name), client.pushed.map { it.type }.toSet())
        } finally {
            sut.close()
            vault.lock()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `corrupt policy names the failure and explicit category choices recover without enabling the other category`() = runBlocking {
        initializeVaultCrypto()
        val directory = Files.createTempDirectory("skerry-settings-ui")
        val crypto = IonspinVaultCrypto()
        val password = "settings privacy test"
        val account = "settings-user"
        val vault = FileVault(directory.resolve("vault.json").toString().toPath(), crypto, "device",
            FileSystem.SYSTEM, now = { "2026-12-15T00:00:00Z" })
        vault.create(password.toCharArray())
        val store = SyncSettingsStore(vault)
        vault.put("private-host", RecordType.HOST, "{}".encodeToByteArray())
        vault.put("private-snippet", RecordType.SNIPPET, "{}".encodeToByteArray())
        vault.put(SyncSettingsStore.SETTINGS_ID, RecordType.SETTINGS, "bad json".encodeToByteArray())
        val client = ReactivatingClient(wrapOwnKey(vault, crypto, password, account), reactivated = false)
        val sut = SyncCoordinator(clientFactory = { client }, crypto = crypto, vault = vault)
        try {
            sut.connect("https://sync.test", account, password.toCharArray())
            sut.status.awaitStatus("the unreadable policy failure") {
                it == SyncStatus.Failed(SyncFailureReason.SyncSettingsUnreadable)
            }
            assertEquals(SyncSettings(false, false), sut.syncSettings.value)
            assertFalse(client.pushed.any { it.id == "private-host" || it.id == "private-snippet" })

            for (choices in listOf(SyncSettings(true, false), SyncSettings(false, true), SyncSettings(false, false))) {
                vault.put(SyncSettingsStore.SETTINGS_ID, RecordType.SETTINGS, "bad json".encodeToByteArray())
                sut.refreshSyncSettings()
                sut.status.awaitStatus("the corrupt policy to remain visible") {
                    it == SyncStatus.Failed(SyncFailureReason.SyncSettingsUnreadable)
                }
                client.pushed.clear()
                sut.setSyncSettings(choices)
                awaitSync("both recovery choices to be saved") {
                    while (runCatching { store.load() }.getOrNull() != choices) delay(20)
                }
                sut.status.awaitStatus("the saved choices to clear the unreadable-policy error") {
                    it !is SyncStatus.Failed || it.reason != SyncFailureReason.SyncSettingsUnreadable
                }
                sut.syncNow()
                sut.status.awaitStatus("sync to recover after saving the category choices") { it is SyncStatus.Online }
                assertEquals(choices, sut.syncSettings.value)
                if (!choices.syncHosts) assertFalse(client.pushed.any { it.id == "private-host" })
                if (!choices.syncSnippets) assertFalse(client.pushed.any { it.id == "private-snippet" })
            }
        } finally {
            sut.close()
            vault.lock()
            directory.toFile().deleteRecursively()
        }
    }
}
