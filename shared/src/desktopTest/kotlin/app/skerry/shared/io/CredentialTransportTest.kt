package app.skerry.shared.io

import app.skerry.shared.ai.AiChatRequest
import app.skerry.shared.ai.AiException
import app.skerry.shared.ai.AiMessage
import app.skerry.shared.ai.AiRole
import app.skerry.shared.ai.OpenAiConfig
import app.skerry.shared.ai.OpenAiProvider
import app.skerry.shared.sync.KtorSyncClient
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncSession
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CredentialTransportTest {
    private val session = SyncSession("alice", "access-secret", "refresh-secret")
    private val prompt = AiChatRequest("model", listOf(AiMessage(AiRole.USER, "private prompt")))

    @Test
    fun `restored sync and sharing credentials never reach a remote HTTP endpoint`() = runBlocking {
        var sends = 0
        val source = HttpClient(MockEngine { sends++; respond("", HttpStatusCode.OK) })
        val sync = KtorSyncClient("http://sync.example.org", source)
        try {
            assertFailsWith<SyncException> { sync.listDevices(session) }
            assertFailsWith<SyncException> { sync.refresh(session) }
            assertFailsWith<SyncException> { sync.listShares(session, "team") }
            assertFailsWith<SyncException> { sync.joinShare(session, "team", "share-123") {} }
            assertEquals(0, sends)
        } finally {
            sync.close()
        }
    }

    @Test
    fun `AI rejects remote HTTP before transmitting either a prompt or API key`() = runBlocking {
        var sends = 0
        val source = HttpClient(MockEngine { sends++; respond("", HttpStatusCode.OK) })
        val provider = OpenAiProvider(OpenAiConfig("api-secret", baseUrl = "http://ai.example.org/v1"), source, source)
        try {
            assertFailsWith<AiException> { provider.chat(prompt).toList() }
            assertFailsWith<AiException> { provider.listModels() }
            assertEquals(0, sends)
        } finally {
            provider.close()
            source.close()
        }
    }

    @Test
    fun `injected service clients do not replay tokens or prompts across redirects`() = runBlocking {
        listOf("http://attacker.example", "https://attacker.example", "http://127.0.0.1:8080").forEach { target ->
            val sent = mutableListOf<String>()
            val source = HttpClient(MockEngine { request ->
                sent += request.url.toString()
                respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, target))
            })
            val sync = KtorSyncClient("https://sync.example.org", source)
            val ai = OpenAiProvider(OpenAiConfig("api-secret"), source, source)
            try {
                assertFailsWith<SyncException> { sync.listDevices(session) }
                assertFailsWith<AiException> { ai.chat(prompt).toList() }
                assertFailsWith<AiException> { ai.listModels() }
                assertEquals(3, sent.size)
                assertEquals(false, sent.any { it.startsWith(target) })
            } finally {
                ai.close()
                sync.close()
            }
        }
    }

    @Test
    fun `plaintext loopback HTTP bypasses the platform proxy while TLS keeps it`() {
        val remote = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 3128))
        val selector = LoopbackDirectProxySelector(object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(remote)
            override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) = Unit
        })
        listOf("http://localhost:8080", "http://127.0.0.1/v1", "http://[::1]:8080").forEach {
            assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI(it)))
        }
        assertEquals(listOf(remote), selector.select(URI("https://sync.example.org")))
    }

    @Test
    fun `pre-send transport guard rejects an HTTP redirect before the engine sees it`() = runBlocking {
        var sends = 0
        val client = HttpClient(MockEngine {
            sends++
            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "http://attacker.example"))
        }) { install(ServiceTransportGuard) }
        try {
            assertFailsWith<IllegalArgumentException> { client.get("http://127.0.0.1:8080") }
            assertEquals(1, sends)
        } finally {
            client.close()
        }
    }
}
