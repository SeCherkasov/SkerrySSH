package app.skerry.shared.sync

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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsPrivacyEngineTest {
    private val session = SyncSession("account", "access", "refresh")
    private val password = "settings privacy test"

    @Test
    fun `unreadable local policy stops pull push and cursor advancement`() = runBlocking {
        withVault { vault ->
            val store = SyncSettingsStore(vault)
            store.save(SyncSettings(syncHosts = false, syncSnippets = false))
            vault.put("private-host", RecordType.HOST, "host".encodeToByteArray())
            vault.put("private-snippet", RecordType.SNIPPET, "snippet".encodeToByteArray())
            val unreadable = object : Vault by vault {
                override fun openPayload(id: String): ByteArray? =
                    if (id == SyncSettingsStore.SETTINGS_ID) null else vault.openPayload(id)
            }
            for (policyVault in listOf(unreadable, vault)) {
                if (policyVault === vault) vault.put(SyncSettingsStore.SETTINGS_ID, RecordType.SETTINGS, "bad json".encodeToByteArray())
                var pulls = 0
                val client = object : FakeSyncClient() {
                    override suspend fun pull(session: SyncSession, since: Long): RecordPage {
                        pulls++
                        return super.pull(session, since)
                    }
                }
                val state = InMemorySyncStateStore().apply { setCursor(session.accountId, 7) }
                assertFailsWith<SyncSettingsUnreadableException> {
                    SyncEngine(client, policyVault, state, settings = { SyncSettingsStore(policyVault).load() }).sync(session)
                }
                assertEquals(0, pulls)
                assertTrue(client.pushed.isEmpty())
                assertEquals(7L, state.cursor(session.accountId))
                assertTrue(vault.records().any { it.id == "private-host" })
                assertTrue(vault.records().any { it.id == "private-snippet" })
            }
        }
    }

    @Test
    fun `malformed incoming policy stops same-page data and cursor until explicit recovery`() = runBlocking {
        withVault { source ->
            withVault { receiver ->
                assertTrue(receiver.adoptDataKey(source.exportDataKey()!!, password.toCharArray()))
                source.put(SyncSettingsStore.SETTINGS_ID, RecordType.SETTINGS, "bad json".encodeToByteArray())
                source.put("remote-host", RecordType.HOST, "host".encodeToByteArray())
                source.put("remote-snippet", RecordType.SNIPPET, "snippet".encodeToByteArray())
                val client = FakeSyncClient(source.records().map { it.toRemote() })
                val state = InMemorySyncStateStore()
                val store = SyncSettingsStore(receiver)
                val engine = SyncEngine(client, receiver, state, settings = store::load)
                assertFailsWith<SyncSettingsUnreadableException> { engine.sync(session) }
                assertTrue(receiver.records().any { it.id == SyncSettingsStore.SETTINGS_ID })
                assertFalse(receiver.records().any { it.id == "remote-host" || it.id == "remote-snippet" })
                assertTrue(client.pushed.isEmpty())
                assertEquals(0L, state.cursor(session.accountId))

                // An explicit choice writes both flags and wins over the unreadable policy by LWW.
                store.save(SyncSettings(syncHosts = false, syncSnippets = false))
                engine.sync(session)
                assertEquals(SyncSettings(syncHosts = false, syncSnippets = false), store.load())
                assertFalse(receiver.records().any { it.id == "remote-host" || it.id == "remote-snippet" })
                assertEquals(setOf(RecordType.SETTINGS.name), client.pushed.map { it.type }.toSet())
                assertEquals(1L, state.cursor(session.accountId))
            }
        }
    }

    private suspend fun withVault(block: suspend (FileVault) -> Unit) {
        initializeVaultCrypto()
        val directory = Files.createTempDirectory("skerry-settings-privacy")
        val vault = FileVault(directory.resolve("vault.json").toString().toPath(), IonspinVaultCrypto(),
            deviceId = directory.fileName.toString(), fileSystem = FileSystem.SYSTEM, now = { "2026-12-15T00:00:00Z" })
        vault.create(password.toCharArray())
        try {
            block(vault)
        } finally {
            vault.lock()
            directory.toFile().deleteRecursively()
        }
    }
}
