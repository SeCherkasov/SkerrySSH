package app.skerry.shared.io

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServiceTransportPolicyTest {
    @Test
    fun `TLS endpoints and explicit loopback development endpoints are accepted`() {
        listOf("https://sync.example.org/base", "HTTPS://EXAMPLE.ORG:8443/v1", "https://192.168.1.5", "https://[2001:db8::1]").forEach {
            assertTrue(ServiceTransportPolicy.allowsHttp(it), it)
        }
        listOf("http://localhost:8080", "HTTP://127.0.0.1/v1", "http://[::1]:11434", "http://[0:0:0:0:0:0:0:1]").forEach {
            assertTrue(ServiceTransportPolicy.allowsHttp(it), it)
        }
        assertTrue(ServiceTransportPolicy.allowsWebSocket("wss://sync.example.org/sync"))
        assertTrue(ServiceTransportPolicy.allowsWebSocket("ws://127.0.0.1:8080/sync"))
    }

    @Test
    fun `plaintext LAN and public addresses and ambiguous authorities are rejected`() {
        listOf(
            "http://sync.example.org", "http://192.168.1.5", "http://10.0.2.2", "http://localhost.attacker.org",
            "http://127.0.0.1.attacker.org", "http://localhost@evil.org", "http://evil.org@localhost",
            "http://evil.org\\@localhost", "http://evil.org#@localhost", "http://evil.org?@localhost",
            "http://localhost:", "http://localhost:65536", "http://localhost:+80", "http://", "http:///localhost",
            "//localhost", "localhost", "https://", "https://:443", "https://user@example.org", "http://[::1]evil.org",
        ).forEach { assertFalse(ServiceTransportPolicy.allowsHttp(it), it) }
        assertFalse(ServiceTransportPolicy.allowsWebSocket("ws://sync.example.org/sync"))
        assertFalse(ServiceTransportPolicy.allowsWebSocket("ws://192.168.1.5/sync"))
        assertFalse(ServiceTransportPolicy.allowsWebSocket("https://sync.example.org/sync"))
    }
}
