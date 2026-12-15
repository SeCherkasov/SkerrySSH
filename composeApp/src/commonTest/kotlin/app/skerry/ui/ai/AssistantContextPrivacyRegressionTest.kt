package app.skerry.ui.ai

import app.skerry.shared.ai.AiChatRequest
import app.skerry.shared.ai.AiDelta
import app.skerry.shared.ai.AiPolicy
import app.skerry.shared.ai.AiProvider
import app.skerry.shared.ai.AiSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AssistantContextPrivacyRegressionTest {
    @Test
    fun `new session sends no recent command output until the user chooses context`() = runTest {
        val requests = mutableListOf<AiChatRequest>()
        val provider = object : AiProvider {
            override fun chat(request: AiChatRequest): Flow<AiDelta> = flow {
                requests += request
                emit(AiDelta("answer"))
            }
            override suspend fun close() {}
        }
        val controller = SessionAssistantController(
            AiPolicy.Balanced,
            settings = { AiSettings(apiKey = "test-key") },
            providerFactory = { provider },
            scope = this,
        )

        controller.ask("How can I check disk usage?", outputs = listOf("PRIVATE_TERMINAL_OUTPUT"))
        advanceUntilIdle()

        assertEquals(1, requests.size)
        assertFalse(requests.single().messages.any { "PRIVATE_TERMINAL_OUTPUT" in it.content })
        assertEquals(0, controller.turns.first().outputs)
        assertEquals(0, controller.contextOutputs)
    }
}
