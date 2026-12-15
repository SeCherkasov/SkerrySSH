package app.skerry.ui.share

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.skerry.ui.desktop.runForm
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class GrantPrivacyRegressionTest {
    @Test
    fun `host grants control with an explicit all viewers action`() {
        var answer: Boolean? = null
        runForm({
            SharePanel(
                state = ShareUiState.Live(
                    teamId = "team", teamName = "Team", shareId = "share", viewers = 2,
                    viewerAccounts = listOf("alice@example.test", "bob@example.test"),
                    inputAllowed = false, inputLocked = false,
                    controlRequestPending = true, controlRequestBy = "alice@example.test",
                ),
                teams = emptyList(), onShare = { _, _ -> }, onAllowInput = {},
                onAnswerRequest = { answer = it }, onStop = {}, onDismiss = {},
            )
        }) {
            onNodeWithText("Allow all viewers").assertExists().performClick()
            assertEquals(true, answer)
            onNodeWithText("Let all viewers type").assertExists()
        }
    }
}
