package app.skerry.ui.host

import app.skerry.shared.host.Host
import app.skerry.shared.ssh.ConnectionType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentForwardingFormStateTest {
    @Test
    fun `forwarding is disabled and confirmations enabled by default`() {
        val draft = NewConnectionFormState().toDraft()
        assertFalse(draft.agentForwarding)
        assertTrue(draft.confirmAgentSignatures)
        assertTrue(draft.agentKeyIds.isEmpty())
    }

    @Test
    fun `editing preserves explicit key allowlist and confirmation choice`() {
        val host = Host("h", "Host", "example.test", username = "user",
            agentForwarding = true, agentKeyIds = listOf("a", "b"), confirmAgentSignatures = false)
        val draft = NewConnectionFormState.fromHost(host).toDraft()
        assertTrue(draft.agentForwarding)
        assertEquals(listOf("a", "b"), draft.agentKeyIds)
        assertFalse(draft.confirmAgentSignatures)
    }

    @Test
    fun `allowlist toggles individual keys and never selects all implicitly`() {
        val form = NewConnectionFormState()
        form.toggleAgentKey("a")
        form.toggleAgentKey("b")
        form.toggleAgentKey("a")
        assertEquals(listOf("b"), form.toDraft().agentKeyIds)
    }

    @Test
    fun `non ssh profiles and jump shell cannot enable forwarding`() {
        val form = NewConnectionFormState().apply { agentForwarding = true; toggleAgentKey("a") }
        form.chooseConnectionType(ConnectionType.TELNET)
        assertFalse(form.toDraft().agentForwarding)
        form.chooseConnectionType(ConnectionType.SSH)
        form.jumpHostId = "jump"
        form.jumpViaShell = true
        assertFalse(form.toDraft().agentForwarding)
    }
}
