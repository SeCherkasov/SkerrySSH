package app.skerry.ui.terminal

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.term_output_accessibility_label
import app.skerry.shared.terminal.TerminalSession
import app.skerry.shared.terminal.TerminalState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals

/** Pointer handlers must follow the funnel's current lifetime after Find replaces the field. */
@OptIn(ExperimentalTestApi::class)
class TerminalImeFocusLifecycleTest {
    @Test
    fun gridClickWhileFindOpenFocusesGridAfterEarlierClick() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val session = SilentSession()
            val state = TerminalScreenState(session, scope)
            runForm({ TerminalScreen(state, Modifier.fillMaxSize(), imeInput = true) }) {
                // Start the suspending pointer handler while its captured Find state is closed.
                clickGrid()
                onNode(hasSetTextAction()).assertIsFocused()
                runOnIdle { state.search.open() }
                waitForIdle()
                val find = onNode(hasSetTextAction())
                find.assertIsFocused()
                clickGrid()
                find.assertIsNotFocused()
                onNodeWithContentDescription(string(Res.string.term_output_accessibility_label)).assertIsFocused()
                onNodeWithContentDescription(string(Res.string.term_output_accessibility_label)).performKeyInput {
                    pressKey(Key.A)
                }
                assertEquals("a", session.sent(), "the grid click must route subsequent keys to the terminal")
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun gridClickAfterSessionClosesFocusesGridAfterEarlierClick() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val live = MutableStateFlow<TerminalState>(TerminalState.Open)
            val session = object : TerminalSession by SilentSession() {
                override val state = live
            }
            val state = TerminalScreenState(session, scope)
            runForm({ TerminalScreen(state, Modifier.fillMaxSize(), imeInput = true) }) {
                clickGrid()
                onNode(hasSetTextAction()).assertIsFocused()
                runOnIdle { live.value = TerminalState.Closed() }
                // StateFlow delivery is asynchronous relative to the test frame clock. Wait for
                // the actual field disposal before exercising the detached-requester path.
                waitUntil("the closed terminal removes its IME field") {
                    onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty()
                }
                clickGrid()
                onNodeWithContentDescription(string(Res.string.term_output_accessibility_label)).assertIsFocused()
            }
        } finally {
            scope.cancel()
        }
    }

    private fun ComposeUiTest.clickGrid() {
        onNodeWithContentDescription(string(Res.string.term_output_accessibility_label)).performMouseInput {
            // The pointer handler belongs to the text underlay, not the full viewport. After
            // close it may retain fewer rows than the viewport and leave bottom padding below it.
            // Stay inside its first rows, below Find's top-right overlay.
            click(Offset(40f, 80f))
        }
        waitForIdle()
    }
}
