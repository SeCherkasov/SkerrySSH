package app.skerry.ui.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class TabStripTitleGrowthTest {
    @Test
    fun `earlier tab labels growing do not hide the active tab`() = runDesktopShell { shell ->
        val sessions = checkNotNull(shell.sessions)
        val host = shell.hosts.hosts.first()
        repeat(8) { index ->
            sessions.openBlank("repro-${index + 3}")
        }
        waitForIdle()
        onTab("repro-10").assertIsDisplayed()

        runOnIdle {
            sessions.tabs.drop(2).dropLast(1).forEachIndexed { index, tab ->
                val pane = tab.focusedPane
                pane.bind(host.id, "long-tab-title-$index", "")
            }
        }
        waitForIdle()
        onTab("repro-10").assertIsDisplayed()
    }
}
