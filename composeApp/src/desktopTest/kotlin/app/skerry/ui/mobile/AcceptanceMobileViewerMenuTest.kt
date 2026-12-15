package app.skerry.ui.mobile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshTarget
import app.skerry.ui.app.LocalSessionShare
import app.skerry.ui.app.LocalSharedSessions
import app.skerry.ui.app.LocalSessions
import app.skerry.ui.app.MobileDesignState
import app.skerry.ui.connection.ConnectionController
import app.skerry.ui.connection.ConnectionUiState
import app.skerry.ui.desktop.WithTestLifecycle
import app.skerry.ui.desktop.fakeTransport
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.term_header_menu
import app.skerry.ui.session.SessionsController
import app.skerry.ui.share.ShareUiState
import app.skerry.ui.share.ViewerControlFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertEquals

/** #511: exercise the actual phone overflow menu with the real shared-viewer control protocol. */
@OptIn(ExperimentalTestApi::class)
class AcceptanceMobileViewerMenuTest {
    @Test fun viewerMenuNeverOffersHostSharing() = menu() { _, _ ->
        onNodeWithText("Share session").assertDoesNotExist()
        onNodeWithText("Stop sharing").assertDoesNotExist()
        onNodeWithText("View only").assertExists()
        onNodeWithText("Request control").assertExists()
    }

    @Test fun staleWatchedPaneCannotBecomeAHostWhenRegistryIsAbsent() = menu(tracked = false) { _, _ ->
        onNodeWithText("Share session").assertDoesNotExist()
        onNodeWithText("Stop sharing").assertDoesNotExist()
        onNodeWithText("View only").assertExists()
        onNodeWithText("Request control").assertDoesNotExist()
    }

    @Test fun viewerCanRequestObserveGrantAndRequestAfterRevoke() = menu { fixture, _ ->
        onNodeWithText("Request control").performClick()
        onNodeWithText("Requested…").assertIsNotEnabled()
        runOnIdle { fixture.host.answerControlRequest(true) }
        onNodeWithText("You can type").assertExists()
        runOnIdle { fixture.host.setInputAllowed(false) }
        onNodeWithText("Request control").assertExists()
    }

    @Test fun productionViewerExplainsWhyControlCannotBeRequested() = menu(production = true) { _, _ ->
        onNodeWithText("Production session: viewers can only watch").assertExists()
        onNodeWithText("Request control").assertDoesNotExist()
        onNodeWithText("Share session").assertDoesNotExist()
        onNodeWithText("Stop sharing").assertDoesNotExist()
    }

    @Test fun returningFromViewerToOwnedTerminalRetainsStopSharing() = menu { fixture, sessions ->
        runOnIdle { sessions.activate("host-pane") }
        onNodeWithContentDescription(string(Res.string.term_header_menu)).performClick()
        onNodeWithText("Stop sharing").performClick()
        runOnIdle { assertEquals(ShareUiState.Off, fixture.host.state) }
    }

    @Test fun mobileHostCanGrantAndRevokeViewerInput() = menu { fixture, sessions ->
        runOnIdle {
            sessions.activate("host-pane")
            // The request comes through the actual viewer channel.
        }
        onNodeWithContentDescription(string(Res.string.term_header_menu)).performClick()
        // Request from the separate viewer while the host's own menu is open.
        kotlinx.coroutines.runBlocking { fixture.viewer.requestControl() }
        onNodeWithText("Allow all viewers").performScrollTo().performClick()
        runOnIdle { kotlin.test.assertTrue((fixture.host.state as ShareUiState.Live).inputAllowed) }
        onNodeWithContentDescription("Let all viewers type").performScrollTo().performClick()
        runOnIdle { kotlin.test.assertFalse((fixture.host.state as ShareUiState.Live).inputAllowed) }
    }

    private fun menu(
        production: Boolean = false,
        tracked: Boolean = true,
        body: ComposeUiTest.(ViewerControlFixture, SessionsController) -> Unit,
    ) {
        val fixture = ViewerControlFixture(production)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var sequence = 0
        val sessions = SessionsController(
            newId = { if (sequence++ == 0) "host-pane" else "mobile-viewer-pane" },
            controllerFactory = { ConnectionController(fakeTransport(), scope) },
        )
        sessions.open(null, "Owned terminal", "root@local", SshTarget("local", username = "root"), SshAuth.Password(""))
        val paneId = sessions.openShared("Watching", "host@test", fixture.viewer)
        if (tracked) fixture.directory.trackWatching(paneId, fixture.viewer)
        try {
            runForm({
                CompositionLocalProvider(
                    LocalSessions provides sessions,
                    LocalSessionShare provides fixture.host,
                    LocalSharedSessions provides if (tracked) fixture.directory else null,
                ) {
                    WithTestLifecycle {
                        Box(Modifier.size(390.dp, 700.dp)) { MobileTerminalScreen(MobileDesignState()) }
                    }
                }
            }) {
                waitUntil(timeoutMillis = 10_000) {
                    sessions.tab("host-pane")?.focusedPane?.controller?.uiState is ConnectionUiState.Connected
                }
                assertIs<ShareUiState.Live>(fixture.host.state)
                onNodeWithContentDescription(string(Res.string.term_header_menu)).performClick()
                body(fixture, sessions)
            }
        } finally {
            sessions.disconnectAll()
            scope.cancel()
            fixture.close()
        }
    }
}
