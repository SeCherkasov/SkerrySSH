package app.skerry.ui.connection

import app.skerry.shared.ssh.AgentDecision
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentSignaturePromptControllerTest {
    @Test
    fun `explicit answers preserve once and session distinction`() = runTest {
        val controller = AgentSignaturePromptController()
        for (decision in listOf(AgentDecision.Once, AgentDecision.Session, AgentDecision.Deny)) {
            val result = async { controller.confirm("host", "key") }
            yield()
            controller.answer(controller.pending.value!!.id, decision)
            assertEquals(decision, result.await())
            assertNull(controller.pending.value)
        }
    }

    @Test
    fun `late answer cannot authorize another host`() = runTest {
        val controller = AgentSignaturePromptController()
        val first = async { controller.confirm("first", "key") }
        yield()
        val stale = controller.pending.value!!.id
        controller.answer(stale, AgentDecision.Once)
        first.await()
        val second = async { controller.confirm("second", "key") }
        yield()
        controller.answer(stale, AgentDecision.Session)
        assertTrue(second.isActive)
        controller.cancelPending()
        assertEquals(AgentDecision.Deny, second.await())
    }

    @Test
    fun `timeout denies and lock drains queued requests`() = runTest {
        val controller = AgentSignaturePromptController()
        val timeout = async { controller.confirm("timeout", "key") }
        yield()
        advanceTimeBy(120_001)
        assertEquals(AgentDecision.Deny, timeout.await())
        val first = async { controller.confirm("first", "key") }
        val second = async { controller.confirm("second", "key") }
        yield()
        controller.cancelPending()
        assertEquals(AgentDecision.Deny, first.await())
        assertEquals(AgentDecision.Deny, second.await())
        assertNull(controller.pending.value)
    }
}
