package app.skerry.shared.host

import app.skerry.shared.vault.FakeVault
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentForwardingHostTest {
    @Test
    fun `old profiles do not enable agent forwarding`() {
        val host = Json.decodeFromString<Host>("""{"id":"h","label":"Host","address":"example.test","username":"user"}""")
        assertFalse(host.agentForwarding)
        assertTrue(host.agentKeyIds.isEmpty())
        assertTrue(host.confirmAgentSignatures)
    }

    @Test
    fun `vault roundtrip preserves explicit forwarding policy`() {
        val vault = FakeVault()
        val host = Host("h", "Host", "example.test", username = "user",
            agentForwarding = true, agentKeyIds = listOf("one", "two"), confirmAgentSignatures = false)
        VaultHostStore(vault).put(host)
        assertEquals(host, VaultHostStore(vault).all().single())
    }

    @Test
    fun `team profile cannot enable access to local agent keys`() {
        val shared = Host("h", "Host", "example.test", username = "user",
            agentForwarding = true, agentKeyIds = listOf("local"), confirmAgentSignatures = false).asTeamShared()
        assertFalse(shared.agentForwarding)
        assertTrue(shared.agentKeyIds.isEmpty())
        assertTrue(shared.confirmAgentSignatures)
    }
}
