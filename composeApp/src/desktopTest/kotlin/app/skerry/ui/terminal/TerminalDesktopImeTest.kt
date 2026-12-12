package app.skerry.ui.terminal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import app.skerry.ui.app.LocalUserActivity
import app.skerry.ui.desktop.FakeShellInput
import app.skerry.ui.desktop.runDesktopShell
import app.skerry.ui.desktop.string
import app.skerry.ui.design.DesignFonts
import app.skerry.ui.design.LocalFonts
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.term_keyboard_input
import app.skerry.ui.theme.SkerryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.awt.Canvas
import java.awt.event.InputEvent
import java.awt.event.KeyEvent as AwtKeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * IME input on the desktop terminal.
 *
 * The IME funnel existed only on the mobile path — the desktop terminal was physical-keyboard-only,
 * so a Wayland input method's committed text (fcitx5, for example) had no route into the PTY and
 * CJK typing died at the terminal grid. These tests carry the desktop shape end to end: the funnel
 * exists in the real shell, its commit reaches the channel exactly once, the keyboard claim keeps
 * it focused, and the special keys still map through the grid while the invisible field holds
 * focus. They go red as long as the desktop has no IME path at all.
 */
@OptIn(ExperimentalTestApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class TerminalDesktopImeTest {

    /**
     * Asserted on the exact count, not on a substring: a double send (key path and commit both
     * firing) is the failure mode this wiring has to rule out, and the session's banner carries
     * none of the committed character to confuse the count.
     */
    @Test
    fun `IME committed text reaches the desktop session`() = runDesktopShell {
        val funnel = onNodeWithContentDescription(string(Res.string.term_keyboard_input))
        funnel.performTextInput(CJK)
        waitUntil("the committed text to reach the channel", timeoutMillis = 10_000) {
            FakeShellInput.all().any { CJK in it }
        }
        // One entry per write; the committed character must appear exactly once across all of them.
        val commits = FakeShellInput.all().sumOf { it.split(CJK).size - 1 }
        assertEquals(1, commits, "the commit reached the channel more than once: ${FakeShellInput.all()}")
    }

    /** Escape is mapped by the grid, not by the funnel — it must survive the funnel holding focus. */
    @Test
    fun `special keys still reach the session while the IME field holds focus`() = runDesktopShell {
        val funnel = onNodeWithContentDescription(string(Res.string.term_keyboard_input))
        funnel.performTextInput(CJK)
        FakeShellInput.clear()
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitUntil("the escape byte to reach the channel", timeoutMillis = 10_000) {
            FakeShellInput.all().any { ESCAPE in it }
        }
        // One entry per write; escape must appear exactly once across all of them.
        val escapes = FakeShellInput.all().sumOf { it.split(ESCAPE).size - 1 }
        assertEquals(1, escapes, "escape reached the channel more than once: ${FakeShellInput.all()}")
    }

    /** A printable hardware key goes through the grid exactly once — the funnel must not echo it. */
    @Test
    fun `printable keys reach the session exactly once while the IME field holds focus`() = runDesktopShell {
        val funnel = onNodeWithContentDescription(string(Res.string.term_keyboard_input))
        funnel.performTextInput(CJK)
        FakeShellInput.clear()
        onRoot().performKeyInput { pressKey(Key.A) }
        waitUntil("the letter to reach the channel", timeoutMillis = 10_000) {
            FakeShellInput.all().any { LETTER in it }
        }
        // One entry per write; the letter must appear exactly once across all of them — the guard
        // in front of the grid is what stops the focused field from typing a second copy.
        val letters = FakeShellInput.all().sumOf { it.split(LETTER).size - 1 }
        assertEquals(1, letters, "the letter reached the channel more than once: ${FakeShellInput.all()}")
    }

    /** AWT sends KEY_TYPED separately from KEY_PRESSED, including for Alt chords. */
    @Test
    fun pairedPressAndTypedEventsReachSessionExactlyOnce() = withDesktopTerminal { session ->
        onNode(hasSetTextAction()).assertIsFocused()
        for (alt in listOf(false, true)) {
            runOnIdle {
                val scene = (this as SkikoComposeUiTest).scene
                scene.sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyDown, codePoint = 'a'.code, isAltPressed = alt))
                scene.sendKeyEvent(KeyEvent(
                    Key.A, KeyEventType.Unknown, codePoint = 'a'.code, isAltPressed = alt,
                    nativeEvent = AwtKeyEvent(
                        Canvas(), AwtKeyEvent.KEY_TYPED, 0,
                        if (alt) InputEvent.ALT_DOWN_MASK else 0,
                        AwtKeyEvent.VK_UNDEFINED, 'a',
                    ),
                ))
                scene.sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyUp, codePoint = 'a'.code, isAltPressed = alt))
            }
        }
        waitForIdle()
        assertEquals("a\u001ba", session.sent())
    }

    /** The keyboard claim keeps the funnel focused on the desktop, and a commit lands exactly once. */
    @Test
    fun `the desktop claim keeps the IME field focused and its commit reaches the PTY once`() = withDesktopTerminal { session ->
        val funnel = onNode(hasSetTextAction())
        funnel.assertIsFocused()
        funnel.performTextInput(CJK)
        waitForIdle()
        assertEquals(CJK, session.sent(), "the committed text never reached the PTY exactly once")
    }

    private fun withDesktopTerminal(body: ComposeUiTest.(SilentSession) -> Unit) = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val session = SilentSession()
            val state = TerminalScreenState(session, scope)

            setContent {
                SkerryTheme {
                    CompositionLocalProvider(
                        LocalFonts provides DesignFonts(FontFamily.Default, FontFamily.Monospace, FontFamily.Default),
                        LocalUserActivity provides {},
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            TerminalScreen(state, Modifier.fillMaxSize(), imeInput = true)
                        }
                    }
                }
            }

            body(session)
        } finally {
            scope.cancel()
        }
    }
}

/** U+4F60 — a committed CJK character no physical key sequence produces. */
private const val CJK = "你"

/** ESC — what the Escape key is on the wire. Written as an escape: the byte is invisible in a diff. */
private const val ESCAPE = "\u001b"

/** A plain lowercase letter — what the A key sends through the grid on a Latin layout. */
private const val LETTER = "a"
