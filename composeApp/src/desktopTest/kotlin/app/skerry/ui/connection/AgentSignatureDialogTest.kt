package app.skerry.ui.connection

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.skerry.shared.ssh.AgentDecision
import app.skerry.ui.design.ModalPresence
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.agent_allow_once
import app.skerry.ui.generated.resources.agent_allow_session
import app.skerry.ui.generated.resources.agent_deny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class AgentSignatureDialogTest {
    @Test
    fun `signature prompt claims focus on deny and blocks terminal input`() {
        val baseline = ModalPresence.openCount
        val controller = AgentSignaturePromptController()
        var answer: AgentDecision? = null
        runForm({
            LaunchedEffect(Unit) { answer = controller.confirm("example.test", "Selected key") }
            AgentSignatureDialog(controller)
        }) {
            assertTrue(ModalPresence.openCount > baseline)
            onNodeWithText(string(Res.string.agent_deny)).assertIsFocused().performClick()
            waitForIdle()
            assertEquals(AgentDecision.Deny, answer)
        }
    }

    @Test
    fun `allow choices produce their exact decision`() {
        for ((label, decision) in listOf(Res.string.agent_allow_once to AgentDecision.Once,
            Res.string.agent_allow_session to AgentDecision.Session)) {
            val controller = AgentSignaturePromptController()
            var answer: AgentDecision? = null
            runForm({
                LaunchedEffect(Unit) { answer = controller.confirm("example.test", "Selected key") }
                AgentSignatureDialog(controller)
            }) {
                onNodeWithText(string(label)).performClick()
                waitForIdle()
                assertEquals(decision, answer)
            }
        }
    }
}
