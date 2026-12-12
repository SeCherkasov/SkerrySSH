package app.skerry.shared.sync

import app.skerry.shared.sync.KtorSyncClient.Companion.syncClientConfig
import app.skerry.shared.team.TeamScopeRef
import app.skerry.shared.team.TeamScopedSyncClient
import app.skerry.shared.vault.FakeVault
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncPushTeamTest {
    @Test
    fun `team quota recovery only repeats the refused bounded PUT in its own scope`() = runTest {
        val vault = object : Vault by FakeVault() {
            override fun records() = listOf(1_600_000, 1_700_000).map {
                VaultRecord("host-$it", RecordType.HOST, 1, "2026-12-12T12:00:00Z", "device", false, ByteArray(it))
            }
        }
        val sizes = mutableListOf<Int>()
        val http = HttpClient(MockEngine { request ->
            assertEquals("/teams/group/records", request.url.encodedPath)
            assertEquals("space", request.url.parameters["scope"])
            if (request.method == HttpMethod.Put) {
                sizes += request.body.toByteArray().size
                if (sizes.size == 1) {
                    return@MockEngine respond("""{"error":"team space storage quota exceeded"}""", HttpStatusCode.PayloadTooLarge)
                }
            }
            respond("""{"records":[],"cursor":0}""", headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }) { syncClientConfig() }
        val transport = KtorSyncClient("https://sync.example.com", http = http)
        try {
            val client = TeamScopedSyncClient(transport, TeamScopeRef("group", "space"))
            val result = SyncEngine(client, vault).sync(SyncSession("account", "token", "refresh"))
            assertEquals(2, result.pushed)
            assertEquals(3, sizes.size)
            assertTrue(sizes.all { it <= 4 * 1024 * 1024 })
            assertTrue(sizes[0] < sizes[1])
            assertEquals(sizes[0], sizes[2])
        } finally {
            transport.close()
        }
    }
}
