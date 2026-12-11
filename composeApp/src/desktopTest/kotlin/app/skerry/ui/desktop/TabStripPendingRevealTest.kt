package app.skerry.ui.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import app.skerry.shared.ssh.SshAuth
import app.skerry.ui.connection.connectionSubtitle
import app.skerry.ui.connection.toTarget
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class TabStripPendingRevealTest {
    @Test
    fun `tab selected during drag appears when pointer is released`() = runDesktopShell { shell ->
        val sessions = checkNotNull(shell.sessions)
        val host = shell.hosts.hosts.first()
        repeat(8) { index ->
            sessions.open(host.id, "repro-${index + 3}", host.connectionSubtitle(), host.toTarget(), SshAuth.Password(""))
        }
        sessions.activate(sessions.tabs.first().id)
        waitForIdle()

        onTab("repro-10").performScrollTo()
        waitForIdle()
        onTab("repro-10").assertIsDisplayed()
        onTab(sessions.tabs[1].focusedPane.title).assertIsNotDisplayed()

        val start = onTab("repro-10").fetchSemanticsNode().boundsInRoot.center
        onRoot().performMouseInput {
            moveTo(start)
            press()
            moveBy(Offset(-30f, 0f))
        }
        onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Tab) } }
        waitForIdle()
        assertEquals(sessions.tabs[1].id, sessions.activeId)

        onRoot().performMouseInput { release() }
        waitForIdle()
        onTab(sessions.tabs[1].focusedPane.title).assertIsDisplayed()
    }
}
