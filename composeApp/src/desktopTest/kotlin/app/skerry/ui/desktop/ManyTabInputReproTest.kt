package app.skerry.ui.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import app.skerry.shared.ssh.SshAuth
import app.skerry.ui.connection.ConnectionUiState
import app.skerry.ui.connection.connectionSubtitle
import app.skerry.ui.connection.toTarget
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ManyTabInputReproTest {
    @Test
    fun `rapid switching among ten connected tabs routes each key to the selected terminal`() = runDesktopShell { shell ->
        val sessions = checkNotNull(shell.sessions)
        val host = shell.hosts.hosts.first()
        repeat(8) { index ->
            sessions.open(host.id, "repro-${index + 3}", host.connectionSubtitle(), host.toTarget(), SshAuth.Password(""))
        }
        assertEquals(10, sessions.tabs.size)
        sessions.activate(sessions.tabs.first().id)
        waitUntil("all ten fake shells connect", timeoutMillis = 20_000) {
            sessions.tabs.all { it.focusedPane.controller.uiState is ConnectionUiState.Connected }
        }
        fun versions() = sessions.tabs.map { it.focusedPane.liveTerminal!!.inputVersion }

        repeat(120) { turn ->
            val before = versions()
            val expected = (turn + 1) % 10
            onRoot().performKeyInput {
                withKeyDown(Key.CtrlLeft) { pressKey(Key.Tab) }
                pressKey(Key.L)
            }
            waitUntil("key routed on switch $turn", timeoutMillis = 3_000) {
                versions() != before
            }
            assertEquals(sessions.tabs[expected].id, sessions.activeId, "selected tab on switch $turn")
            val after = versions()
            assertEquals(before.mapIndexed { index, value -> value + if (index == expected) 1 else 0 }, after,
                "the key reached a different terminal on switch $turn")
        }
    }

    @Test
    fun `active tabs remain visible as the strip grows from five to ten`() = runDesktopShell { shell ->
        val sessions = checkNotNull(shell.sessions)
        val host = shell.hosts.hosts.first()
        for (index in 3..10) {
            val id = sessions.open(host.id, "repro-$index", host.connectionSubtitle(), host.toTarget(), SshAuth.Password(""))
            if (index in listOf(5, 8, 9, 10)) {
                waitForIdle()
                assertEquals(id, sessions.activeId)
                onTab("repro-$index").assertIsDisplayed()
            }
        }
    }
}
