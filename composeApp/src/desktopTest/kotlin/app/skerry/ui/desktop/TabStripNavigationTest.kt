package app.skerry.ui.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import app.skerry.shared.ssh.SshAuth
import app.skerry.ui.connection.connectionSubtitle
import app.skerry.ui.connection.toTarget
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.shell_tip_new_tab
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class TabStripNavigationTest {
    @Test
    fun `keyboard wrap reveals the active tab and keeps new tab available`() = runDesktopShell { shell ->
        val sessions = checkNotNull(shell.sessions)
        val host = shell.hosts.hosts.first()
        repeat(8) { index ->
            sessions.open(host.id, "repro-${index + 3}", host.connectionSubtitle(), host.toTarget(), SshAuth.Password(""))
        }
        sessions.activate(sessions.tabs.first().id)
        waitForIdle()

        onRoot().performKeyInput {
            withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        }
        waitForIdle()
        assertEquals(sessions.tabs.last().id, sessions.activeId)
        onTab("repro-10").assertIsDisplayed()
        onNodeWithContentDescription(string(Res.string.shell_tip_new_tab)).assertIsDisplayed()

        onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Tab) } }
        waitForIdle()
        assertEquals(sessions.tabs.first().id, sessions.activeId)
        onTab(sessions.tabs.first().focusedPane.title).assertIsDisplayed()
    }
}
