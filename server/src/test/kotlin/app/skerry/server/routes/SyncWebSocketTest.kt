package app.skerry.server.routes

import app.skerry.server.configureServer
import app.skerry.sync.wire.TokenResponse
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.FrameTooBigException
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.slf4j.Logger
import kotlin.test.Test
import kotlin.test.assertEquals

class SyncWebSocketTest {

    private val accountId = "alice@example.com"
    private val password = "auth-key-hex-abc123"

    @Test
    fun `client close frame ends the session and releases the notifier subscription`() = testApplication {
        val services = testServices()
        application { configureServer(services) }
        val client = createClient {
            install(ContentNegotiation) { json() }
            install(WebSockets)
        }
        val tokens: TokenResponse = client.registerAccount(accountId, password)

        client.webSocket("/sync", request = { bearerAuth(tokens.accessToken) }) {
            // Wait for all server subscriptions to register, then verify the push channel itself.
            withTimeout(2_000) { services.notifier.subscriptions.first { it >= WS_SUBSCRIPTIONS } }
            // A fifth notifier channel would make every `>= WS_SUBSCRIPTIONS` wait pass before its
            // collector subscribed, and a publish would be lost — fail here instead, once.
            assertEquals(WS_SUBSCRIPTIONS, services.notifier.subscriptions.value)
            services.notifier.publish(accountId, 7)
            val frame = withTimeout(2_000) { incoming.receive() } as Frame.Text
            assertEquals("7", frame.readText())
            close(CloseReason(CloseReason.Codes.NORMAL, "done"))
        }

        // The subscription must release immediately after close, not linger until the next publish.
        withTimeout(2_000) { services.notifier.subscriptions.first { it == 0 } }
    }

    @Test
    fun `oversized client frame closes the session instead of being buffered`() = testApplication {
        val services = testServices()
        val rejectedSize = CompletableDeferred<Long>()
        environment {
            val delegate = log
            log = object : Logger by delegate {
                override fun error(message: String?, cause: Throwable?) {
                    if (cause is FrameTooBigException) {
                        rejectedSize.complete(cause.frameSize)
                    } else {
                        delegate.error(message, cause)
                    }
                }
            }
        }
        application { configureServer(services) }
        val client = createClient {
            install(ContentNegotiation) { json() }
            install(WebSockets)
        }
        val tokens: TokenResponse = client.registerAccount(accountId, password)

        client.webSocket("/sync", request = { bearerAuth(tokens.accessToken) }) {
            withTimeout(2_000) { services.notifier.subscriptions.first { it >= WS_SUBSCRIPTIONS } }
            // One byte over the server's 4096-byte limit.
            send(Frame.Text("x".repeat(4097)))
            val reason = withTimeout(2_000) { closeReason.await() }
            // Ktor's in-memory transport can report 1006 if it shuts down before the client
            // reads the close frame. Always verify the server rejected this exact frame.
            assertEquals(4097L, withTimeout(2_000) { rejectedSize.await() })
            if (reason?.code?.toInt() != 1006) {
                assertEquals(CloseReason.Codes.TOO_BIG.code, reason?.code)
            }
        }

        withTimeout(2_000) { services.notifier.subscriptions.first { it == 0 } }
    }

    @Test
    fun `revoked device is disconnected with VIOLATED_POLICY on next notification`() = testApplication {
        val services = testServices()
        application { configureServer(services) }
        val client = createClient {
            install(ContentNegotiation) { json() }
            install(WebSockets)
        }
        val tokens: TokenResponse = client.registerAccount(accountId, password, deviceId = "devA")

        client.webSocket("/sync", request = { bearerAuth(tokens.accessToken) }) {
            withTimeout(2_000) { services.notifier.subscriptions.first { it >= WS_SUBSCRIPTIONS } }
            // JWT is checked only at handshake; revocation after connect must be rechecked on
            // every notification and close the session instead of pushing further.
            services.devices.revoke(accountId, "devA")
            services.notifier.publish(accountId, 1)
            val reason = withTimeout(2_000) { closeReason.await() }
            assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, reason?.code)
        }
    }

    @Test
    fun `a socket opened before its device was revoked and signed back in is closed on the next notification`() = testApplication {
        val services = testServices()
        application { configureServer(services) }
        val client = createClient {
            install(ContentNegotiation) { json() }
            install(WebSockets)
        }
        val tokens: TokenResponse = client.registerAccount(accountId, password, deviceId = "devA")

        client.webSocket("/sync", request = { bearerAuth(tokens.accessToken) }) {
            withTimeout(2_000) { services.notifier.subscriptions.first { it >= WS_SUBSCRIPTIONS } }
            // The re-login clears the revoked flag; only the token generation still tells this
            // socket's token from the new one — the same state a password change leaves the
            // acting device's older sockets in.
            services.devices.revoke(accountId, "devA")
            client.srpLogin(accountId, password, deviceId = "devA", deviceName = "Laptop A")
            services.notifier.publish(accountId, 1)
            val reason = withTimeout(2_000) { closeReason.await() }
            assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, reason?.code)
        }
    }
}
