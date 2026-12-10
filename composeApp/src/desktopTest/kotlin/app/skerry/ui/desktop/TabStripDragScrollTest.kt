package app.skerry.ui.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import app.skerry.shared.ssh.SshAuth
import app.skerry.ui.connection.connectionSubtitle
import app.skerry.ui.connection.toTarget
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class TabStripDragScrollTest {
    @Test
    fun `dragging a visible tab does not reveal the inactive tail`() = runDesktopShell { shell ->
        val sessions = checkNotNull(shell.sessions)
        val host = shell.hosts.hosts.first()
        repeat(8) { index ->
            sessions.open(host.id, "repro-${index + 3}", host.connectionSubtitle(), host.toTarget(), SshAuth.Password(""))
        }
        waitForIdle()
        onTab("repro-10").assertIsDisplayed()

        val firstName = sessions.tabs.first().focusedPane.title
        val secondName = sessions.tabs[1].focusedPane.title
        onTab(firstName).performScrollTo()
        waitForIdle()
        onTab(firstName).assertIsDisplayed()
        onTab("repro-10").assertIsNotDisplayed()

        val start = onTab(firstName).fetchSemanticsNode().boundsInRoot.center
        val target = onTab(secondName).fetchSemanticsNode().boundsInRoot.center
        onRoot().performMouseInput {
            moveTo(start)
            press()
            repeat(8) { moveBy(Offset((target.x - start.x + 12f) / 8f, 0f)) }
        }
        waitForIdle()
        onTab(firstName).assertIsDisplayed()
        onTab("repro-10").assertIsNotDisplayed()
        onRoot().performMouseInput { release() }
    }
}
