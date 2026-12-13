package app.skerry.ui.share

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.text.font.FontFamily
import app.skerry.ui.design.DesignFonts
import app.skerry.ui.design.LocalFonts
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import app.skerry.shared.share.SessionShareClient
import app.skerry.shared.share.SessionShareCodec
import app.skerry.shared.share.ShareChannel
import app.skerry.shared.share.ShareEvent
import app.skerry.shared.share.ShareFrame
import app.skerry.shared.share.SharedSessionInfo
import app.skerry.shared.share.SharedSessionViewer
import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshConnection
import app.skerry.shared.ssh.SshTarget
import app.skerry.shared.ssh.SshTransport
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.terminal.TerminalState
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.app.LocalSharedSessions
import app.skerry.ui.connection.ConnectionController
import app.skerry.ui.session.Session
import app.skerry.ui.sync.ShareLink
import app.skerry.ui.terminal.ToolbarRequest
import app.skerry.ui.theme.SkerryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

@OptIn(ExperimentalTestApi::class)
class ViewerControlAcceptanceTest {
    @Test
    fun `grant consumes a request so revoke permits the next request`() = runDesktopComposeUiTest {
        val fixture = ViewerControlFixture(production = false)
        try {
            setContent {
                SkerryTheme {
                    CompositionLocalProvider(
                        LocalFonts provides DesignFonts(FontFamily.Default, FontFamily.Monospace, FontFamily.Default),
                        LocalSharedSessions provides fixture.directory,
                    ) {
                        ShareSessionButton(fixture.session, null, emptyList(), fixture.request)
                    }
                }
            }
            runOnIdle { fixture.request.raise() }
            onNodeWithText("Request control").performClick()
            onNodeWithText("Requested…").assertExists()
            runOnIdle { assertTrue((fixture.host.state as ShareUiState.Live).controlRequestPending) }
            runOnIdle { fixture.host.answerControlRequest(true) }
            onNodeWithText("You can type").assertExists()
            runOnIdle {
                fixture.host.setInputAllowed(false)
                fixture.clock += CONTROL_PROMPT_FLOOR
            }

            onNodeWithText("Requested…").assertDoesNotExist()
            onNodeWithText("Request control").performClick()
            onNodeWithText("Requested…").assertExists()
            runOnIdle { assertTrue((fixture.host.state as ShareUiState.Live).controlRequestPending) }
        } finally {
            fixture.close()
        }
    }
}

/** Real host/controller/viewer protocol, with only the network and SSH transport replaced. */
internal class ViewerControlFixture(production: Boolean) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val crypto = IonspinVaultCrypto()
    private val hostEvents = Channel<ShareEvent>(Channel.UNLIMITED)
    private val guestEvents = Channel<ShareEvent>(Channel.UNLIMITED)
    private val hostChannel = endpoint(hostEvents, guestEvents)
    private val guestChannel = endpoint(guestEvents, hostEvents)
    val shellInput = mutableListOf<ByteArray>()
    val request = ToolbarRequest()
    val clock = TestTimeSource()
    val host: SessionShareController
    val viewer: SharedSessionViewer
    val directory: SharedSessionsController
    val session: Session

    init {
        runBlocking { initializeVaultCrypto() }
        val key = crypto.newDataKey()
        val client = object : SessionShareClient {
            override suspend fun listShares(session: SyncSession, teamId: String): List<SharedSessionInfo> = emptyList()
            override suspend fun hostShare(
                session: SyncSession, teamId: String, shareId: String, meta: ByteArray,
                block: suspend (ShareChannel) -> Unit,
            ) = block(hostChannel)
            override suspend fun joinShare(
                session: SyncSession, teamId: String, shareId: String, block: suspend (ShareChannel) -> Unit,
            ) = block(guestChannel)
        }
        val link = ShareLink(SyncSession("host@test", "access", "refresh"), client)
        host = SessionShareController({ link }, { key }, crypto, { "acceptance" }, scope, controlGate = ControlRequestGate(clock))
        host.share(
            "team", "Team", "host-pane", "Host",
            ShareSource(MutableSharedFlow(), { shellInput += it }, { ShareFrame.Resize(80, 24) }, MutableStateFlow(TerminalState.Open)),
            readOnlyOnly = production,
        )
        viewer = SharedSessionViewer(SessionShareCodec(crypto, "acceptance"), key, guestChannel, scope)
        scope.launch { viewer.output.collect {} }
        directory = SharedSessionsController({ link }, { emptyList() }, { key }, crypto, scope)
        directory.trackWatching("viewer-pane", viewer)
        val transport = object : SshTransport {
            override suspend fun connect(target: SshTarget, auth: SshAuth): SshConnection = error("No SSH needed")
        }
        session = Session("viewer-pane", null, "Watching", "host@test", ConnectionController(transport, scope))
        runBlocking { hostEvents.send(ShareEvent.Viewers(1, listOf("viewer@test"))) }
    }

    private fun endpoint(incoming: Channel<ShareEvent>, outgoing: Channel<ShareEvent>) = object : ShareChannel {
        override suspend fun send(frame: ByteArray) { outgoing.send(ShareEvent.Data(frame, from = "viewer@test")) }
        override suspend fun receive(): ShareEvent? = incoming.receiveCatching().getOrNull()
        override suspend fun close() { incoming.close() }
    }

    fun close() { scope.cancel() }
}
