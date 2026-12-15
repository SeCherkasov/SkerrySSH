package app.skerry.server.routes

import app.skerry.server.config.ServerConfig
import app.skerry.server.configureServer
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals

class RegistrationPolicyTest {

    @Test
    fun invalidCapCannotSilentlyDisableTheLimit() {
        for (invalid in listOf("-1", "one", "9999999999")) {
            assertFailsWith<IllegalArgumentException> {
                ServerConfig.fromEnv(mapOf("SKERRY_MAX_ACCOUNTS" to invalid))
            }
        }
        assertEquals(0, ServerConfig.fromEnv(mapOf("SKERRY_MAX_ACCOUNTS" to "0")).maxAccounts)
    }

    @Test
    fun onlyOneRegistrationCanTakeTheLastSlot() = testApplication {
        val services = testServices(extraEnv = mapOf("SKERRY_MAX_ACCOUNTS" to "1"))
        application { configureServer(services) }
        val client = createClient { install(ContentNegotiation) { json() } }
        val results = coroutineScope {
            (1..3).map { async { client.registerAccountResponse("test$it@example.com", "pw-hex-$it").status } }.awaitAll()
        }
        assertEquals(1, results.count { it == HttpStatusCode.OK })
        assertEquals(2, results.count { it == HttpStatusCode.Forbidden })
    }

    @Test
    fun `open registration accepts a new account`() = testApplication {
        val services = testServices(extraEnv = mapOf("SKERRY_REGISTRATION" to "open"))
        application { configureServer(services) }
        val client = createClient { install(ContentNegotiation) { json() } }

        val resp = client.registerAccountResponse("alice@example.com", "pw-hex-1")
        assertEquals(HttpStatusCode.OK, resp.status)
    }

    @Test
    fun `closed registration rejects a new account with 403`() = testApplication {
        val services = testServices(extraEnv = mapOf("SKERRY_REGISTRATION" to "closed"))
        application { configureServer(services) }
        val client = createClient { install(ContentNegotiation) { json() } }

        val resp = client.registerAccountResponse("alice@example.com", "pw-hex-1")
        assertEquals(HttpStatusCode.Forbidden, resp.status)
    }

    @Test
    fun `account cap rejects registration once the limit is reached`() = testApplication {
        val services = testServices(extraEnv = mapOf("SKERRY_MAX_ACCOUNTS" to "1"))
        application { configureServer(services) }
        val client = createClient { install(ContentNegotiation) { json() } }

        assertEquals(HttpStatusCode.OK, client.registerAccountResponse("first@example.com", "pw-hex-1").status)
        assertEquals(HttpStatusCode.Forbidden, client.registerAccountResponse("second@example.com", "pw-hex-2").status)
    }

    @Test
    fun `default config leaves registration open`() = testApplication {
        val services = testServices()
        application { configureServer(services) }
        val client = createClient { install(ContentNegotiation) { json() } }

        assertEquals(HttpStatusCode.OK, client.registerAccountResponse("alice@example.com", "pw-hex-1").status)
    }
}
