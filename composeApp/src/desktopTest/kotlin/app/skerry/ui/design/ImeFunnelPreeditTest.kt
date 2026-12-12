package app.skerry.ui.design

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import app.skerry.ui.desktop.runForm
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Real platform edits exercise the field's composing state, not just its emission helper. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class ImeFunnelPreeditTest {
    @Test
    fun activePreeditIsPrivateAndCommitEmitsOnce() = withPreedit { request, typed, _ ->
        runOnIdle { request.onEditCommand(listOf(SetComposingTextCommand("secret", 1))) }
        waitForIdle()
        assertNotNull(request.value().composition, "the IME must still be composing")
        assertEquals(FUNNEL_TEXT + "secret", request.value().text)
        assertEquals(emptyList(), typed)
        assertPrivateSemantics()
        runOnIdle { request.onEditCommand(listOf(CommitTextCommand("你", 1))) }
        waitForIdle()
        assertEquals(listOf("你"), typed)
        assertEquals(FUNNEL_TEXT, request.value().text)
        assertPrivateSemantics()
    }

    @Test
    fun blurDiscardsPrivatePreedit() = withPreedit { request, typed, blur ->
        runOnIdle { request.onEditCommand(listOf(SetComposingTextCommand("secret", 1))) }
        waitForIdle()
        assertNotNull(request.value().composition)
        assertPrivateSemantics()
        runOnIdle { blur() }
        waitForIdle()
        assertEquals(emptyList(), typed)
        assertEquals(FUNNEL_TEXT, request.value().text, "blur must discard the uncommitted buffer")
        assertPrivateSemantics()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.assertPrivateSemantics() {
        for (unmerged in listOf(false, true)) {
            val config = onNode(hasSetTextAction(), useUnmergedTree = unmerged).fetchSemanticsNode().config
            assertEquals(FUNNEL_TEXT, config.getOrNull(SemanticsProperties.EditableText)?.text)
            assertEquals(FUNNEL_TEXT, config.getOrNull(SemanticsProperties.InputText)?.text)
            val layouts = mutableListOf<TextLayoutResult>()
            config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            assertEquals(emptyList(), layouts, "layout semantics must not expose preedit")
            assertTrue(config.getOrNull(SemanticsActions.CopyText)?.action?.invoke() != true)
            assertTrue(config.getOrNull(SemanticsActions.CutText)?.action?.invoke() != true)
        }
    }

    private fun withPreedit(
        body: androidx.compose.ui.test.ComposeUiTest.(PlatformTextInputMethodRequest, List<String>, () -> Unit) -> Unit,
    ) {
        val typed = mutableListOf<String>()
        val focus = FocusRequester()
        var request: PlatformTextInputMethodRequest? = null
        var blur: () -> Unit = {}
        runForm({
            val manager = LocalFocusManager.current
            blur = { manager.clearFocus(force = true) }
            InterceptPlatformTextInput({ incoming, _ ->
                request = incoming
                awaitCancellation()
            }) {
                ImeFunnelField("input", Modifier.focusRequester(focus), KeyboardOptions.Default) { typed += it }
            }
        }) {
            runOnIdle { focus.requestFocus() }
            waitForIdle()
            body(assertNotNull(request), typed, blur)
        }
    }
}
