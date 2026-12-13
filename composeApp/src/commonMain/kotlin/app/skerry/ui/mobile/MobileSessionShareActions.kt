package app.skerry.ui.mobile

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.skerry.shared.share.ShareFrame
import app.skerry.shared.share.SharedSessionViewer
import app.skerry.ui.app.LocalSharedSessions
import app.skerry.ui.connection.ConnectionUiState
import app.skerry.ui.design.Txt
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.share_control_asked
import app.skerry.ui.generated.resources.share_control_granted
import app.skerry.ui.generated.resources.share_control_request
import app.skerry.ui.generated.resources.share_input_locked
import app.skerry.ui.generated.resources.share_read_only
import app.skerry.ui.generated.resources.share_session
import app.skerry.ui.generated.resources.share_starting
import app.skerry.ui.session.Session
import app.skerry.ui.share.SessionShareController
import app.skerry.ui.share.SharePanel
import app.skerry.ui.share.ShareSource
import app.skerry.ui.share.ShareUiState
import app.skerry.ui.share.viewersMayOnlyWatch
import app.skerry.ui.theme.Skerry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Viewer permissions and host consent occupy the same menu slot, as on the desktop toolbar. */
@Composable
internal fun MobileSessionShareActions(
    session: Session?,
    controller: SessionShareController?,
    teams: List<Pair<String, String>>,
    onClose: () -> Unit,
) {
    val directory = LocalSharedSessions.current
    val viewer = directory?.watching?.get(session?.id)
    if (viewer != null) {
        MobileViewerControl(viewer)
        return
    }
    if (session?.controller?.isWatched == true) {
        // The registry can disappear before the watched pane does. Its absence never grants ownership.
        Txt(stringResource(Res.string.share_read_only), size = 12.sp, color = Skerry.colors.dim)
        return
    }
    if (session == null || controller == null) return
    val terminal = (session.controller.uiState as? ConnectionUiState.Connected)?.terminal ?: return
    val shareState = controller.state
    if (shareState is ShareUiState.Live) {
        // A single share controller serves every tab. Never grant input to a different shell.
        if (controller.sharedPaneId != session.id) return
        fun stillSharing() = controller.sharedPaneId == session.id &&
            (controller.state as? ShareUiState.Live)?.shareId == shareState.shareId
        SharePanel(
            state = shareState,
            teams = teams,
            onShare = { _, _ -> },
            onAllowInput = { if (stillSharing()) controller.setInputAllowed(it) },
            onAnswerRequest = { if (stillSharing()) controller.answerControlRequest(it) },
            onStop = {
                if (stillSharing()) controller.stop()
                onClose()
            },
            onDismiss = onClose,
        )
    } else if (shareState is ShareUiState.Starting) {
        Txt(stringResource(Res.string.share_starting), size = 12.sp, color = Skerry.colors.dim)
    } else {
        val target = teams.firstOrNull() ?: return
        MobileSheetButton(
            label = stringResource(Res.string.share_session),
            onClick = {
                // Recheck ownership at submission, including a viewer registry changing after composition.
                if (!session.controller.isWatched && directory?.watching?.containsKey(session.id) != true &&
                    (session.controller.uiState as? ConnectionUiState.Connected)?.terminal === terminal
                ) {
                    controller.share(
                        teamId = target.first,
                        teamName = target.second,
                        paneId = session.id,
                        label = session.displayTitle.ifBlank { session.subtitle },
                        source = ShareSource(
                            output = terminal.ptyOutput,
                            toShell = { terminal.sendSharedInput(it) },
                            geometry = { ShareFrame.Resize(terminal.cols, terminal.rows) },
                            sessionState = terminal.state,
                        ),
                        readOnlyOnly = viewersMayOnlyWatch(terminal.guardPolicy),
                    )
                    onClose()
                }
            },
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            icon = "cast",
            filled = false,
        )
    }
}

@Composable
private fun MobileViewerControl(viewer: SharedSessionViewer) {
    val granted by viewer.controlGranted.collectAsState()
    val pending by viewer.controlRequestPending.collectAsState()
    val allowed by viewer.controlRequestsAllowed.collectAsState()
    val scope = rememberCoroutineScope()
    val status = when {
        !allowed -> Res.string.share_input_locked
        granted -> Res.string.share_control_granted
        else -> Res.string.share_read_only
    }
    Txt(stringResource(status), size = 12.sp, color = Skerry.colors.dim, modifier = Modifier.padding(bottom = 8.dp))
    if (allowed && !granted) {
        MobileSheetButton(
            label = stringResource(if (pending) Res.string.share_control_asked else Res.string.share_control_request),
            onClick = {
                scope.launch {
                    runCatching { viewer.requestControl() }.onFailure {
                        // A failed send leaves the request available for retry; cancellation belongs to the scope.
                        if (it is CancellationException) throw it
                    }
                }
            },
            enabled = !pending,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            icon = "front_hand",
            filled = false,
        )
    }
}
