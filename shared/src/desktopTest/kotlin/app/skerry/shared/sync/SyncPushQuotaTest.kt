package app.skerry.shared.sync

import app.skerry.server.config.ServerConfig
import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import java.net.ServerSocket
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class SyncPushQuotaTest {
    @Test
    fun `a later shrinking host makes room for an earlier credential at the account quota`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val dir = Files.createTempDirectory("skerry-sync-quota")
        val mib = 1024 * 1024
        val config = ServerConfig.fromEnv(
            mapOf(
                "SKERRY_DB_URL" to "jdbc:sqlite:${dir.resolve("quota.db")}",
                "SKERRY_JWT_SECRET" to "quota-test-secret-not-default",
                "SKERRY_MAX_ACCOUNT_BYTES" to (3 * mib).toString(),
            ),
        )
        val server = startTestServer(config, port)
        val client = KtorSyncClient("http://127.0.0.1:$port")
        try {
            val session = client.register("quota@example.com", ByteArray(32) { 1 }, ByteArray(48), DeviceInfo("dev", "Laptop"))
            val small = ByteArray(mib)
            val large = ByteArray(2 * mib)
            val key = VaultRecord("key", RecordType.CREDENTIAL, 1, "2026-12-12T12:00:00Z", "dev", false, small)
            val host = key.copy(id = "host", type = RecordType.HOST, blob = large)
            client.push(session, listOf(key.toRemote()))
            val tip = client.push(session, listOf(host.toRemote())).cursor
            val state = InMemorySyncStateStore().apply { setCursor(session.accountId, tip) }
            val vault = object : Vault by FakeVault() {
                override fun records() = listOf(key.copy(version = 2, blob = large), host.copy(version = 2, blob = small))
            }
            val result = SyncEngine(client, vault, state).sync(session)
            assertEquals(2, result.pushed)
            assertEquals(tip + 2, result.cursor)
            val stored = client.pull(session, 0).records
            assertEquals(mapOf("key" to large.size, "host" to small.size), stored.associate { it.id to it.blob.size })
            assertEquals(listOf(2L, 2L), stored.map { it.version })
        } finally {
            client.close()
            server.stop(100, 100)
            dir.toFile().deleteRecursively()
        }
    }
}
