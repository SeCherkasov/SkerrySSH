package app.skerry.shared.sync

import app.skerry.shared.sync.KtorSyncClient.Companion.syncClientConfig
import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import app.skerry.sync.wire.PushRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncPushWireLimitTest {
    @Test
    fun `three MiB of blobs plus escaped metadata are split before reaching the server`() = runTest {
        val records = List(2) { index ->
            VaultRecord(
                "узел\n\"$index", RecordType.HOST, 1, "2026-12-12T12:00:00Z", "device", false,
                ByteArray(3 * 1024 * 1024 / 2),
            )
        }
        val vault = object : Vault by FakeVault() {
            override fun records() = records
        }
        val sizes = mutableListOf<Int>()
        val ids = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Put) {
                val body = request.body.toByteArray()
                sizes += body.size
                ids += Json.decodeFromString<PushRequest>(body.decodeToString()).records.map { it.id }
            }
            respond("""{"records":[],"cursor":0}""", headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }) { syncClientConfig() }
        val client = KtorSyncClient("https://sync.example.com", http = http)
        try {
            val result = SyncEngine(client, vault).sync(SyncSession("account", "token", "refresh"))
            assertTrue(sizes.all { it <= 4 * 1024 * 1024 }, "Encoded request sizes: $sizes")
            assertEquals(2, sizes.size)
            assertEquals(records.map { it.id }, ids)
            assertEquals(2, result.pushed)
        } finally {
            client.close()
        }
    }
}
