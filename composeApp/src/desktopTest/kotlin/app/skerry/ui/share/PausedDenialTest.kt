package app.skerry.ui.share

import app.skerry.shared.share.SessionShareClient
import app.skerry.shared.share.SessionShareCodec
import app.skerry.shared.share.ShareChannel
import app.skerry.shared.share.ShareDirection
import app.skerry.shared.share.ShareEvent
import app.skerry.shared.share.ShareFrame
import app.skerry.shared.share.SharedSessionInfo
import app.skerry.shared.share.SharedSessionViewer
import app.skerry.shared.sync.SyncSession
import app.skerry.shared.terminal.TerminalState
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.sync.ShareLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PausedDenialTest {
    @Test
    fun `another request remains retryable until a paused refusal has reached the viewer`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        val codec = SessionShareCodec(crypto, "paused-denial")
        val hostEvents = Channel<ShareEvent>(Channel.UNLIMITED)
        val viewerEvents = Channel<ShareEvent>(Channel.UNLIMITED)
        val refusalStarted = CompletableDeferred<Unit>()
        val releaseRefusal = CompletableDeferred<Unit>()
        val scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val clock = TestTimeSource()
        val hostChannel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) {
                val opened = codec.open(key, frame, ShareDirection.HOST_TO_GUEST)
                if (opened == ShareFrame.ControlState(false)) {
                    refusalStarted.complete(Unit)
                    releaseRefusal.await()
                }
                viewerEvents.send(ShareEvent.Data(frame))
            }
            override suspend fun receive(): ShareEvent? = hostEvents.receiveCatching().getOrNull()
            override suspend fun close() { hostEvents.close() }
        }
        val viewerChannel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) { hostEvents.send(ShareEvent.Data(frame, "other@test")) }
            override suspend fun receive(): ShareEvent? = viewerEvents.receiveCatching().getOrNull()
            override suspend fun close() { viewerEvents.close() }
        }
        val client = object : SessionShareClient {
            override suspend fun listShares(session: SyncSession, teamId: String): List<SharedSessionInfo> = emptyList()
            override suspend fun hostShare(
                session: SyncSession, teamId: String, shareId: String, meta: ByteArray,
                block: suspend (ShareChannel) -> Unit,
            ) = block(hostChannel)
            override suspend fun joinShare(
                session: SyncSession, teamId: String, shareId: String, block: suspend (ShareChannel) -> Unit,
            ) = block(viewerChannel)
        }
        val link = ShareLink(SyncSession("host@test", "access", "refresh"), client)
        val host = SessionShareController({ link }, { key }, crypto, { "paused-denial" }, scope, controlGate = ControlRequestGate(clock))
        host.share(
            "team", "Team", "pane", "Host",
            ShareSource(MutableSharedFlow(), {}, { ShareFrame.Resize(80, 24) }, MutableStateFlow(TerminalState.Open)),
            readOnlyOnly = false,
        )
        val viewer = SharedSessionViewer(codec, key, viewerChannel, scope)
        scope.launch { viewer.output.collect {} }
        hostEvents.send(ShareEvent.Data(codec.seal(key, ShareFrame.ControlRequest(1), ShareDirection.GUEST_TO_HOST), "first@test"))
        runCurrent()
        assertTrue((host.state as ShareUiState.Live).controlRequestPending)
        clock += CONTROL_PROMPT_FLOOR
        host.answerControlRequest(false)
        runCurrent()
        assertTrue(refusalStarted.isCompleted, "the refusal did not reach the paused socket")

        viewer.requestControl()
        runCurrent()
        assertFalse((host.state as ShareUiState.Live).controlRequestPending, "B was admitted before A's refusal reached the socket")
        assertFalse(viewer.controlRequestPending.value)
        releaseRefusal.complete(Unit)
        runCurrent()
        viewer.requestControl()
        runCurrent()
        assertTrue((host.state as ShareUiState.Live).controlRequestPending)
        assertTrue(viewer.controlRequestPending.value, "B's retry must be acknowledged after A's refusal")
    }
}
