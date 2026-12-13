package app.skerry.shared.share

import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ProductionControlPolicyTest {
    @Test
    fun `production policy survives the codec and forbids input even with an accidental grant`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        val codec = SessionShareCodec(crypto, "production")
        val events = Channel<ShareEvent>(Channel.UNLIMITED)
        val sent = mutableListOf<ShareFrame?>()
        val channel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) { sent += codec.open(key, frame, ShareDirection.HOST_TO_GUEST) }
            override suspend fun receive(): ShareEvent? = events.receiveCatching().getOrNull()
            override suspend fun close() { events.close() }
        }
        val typed = mutableListOf<ByteArray>()
        var asked = false
        val host = SessionShareHost(
            codec, key, channel, MutableSharedFlow(), { typed += it },
            SessionShareHost.Callbacks(
                geometry = { ShareFrame.Resize(80, 24) },
                allowInput = { true },
                onViewers = {},
                onControlRequest = {
                    asked = true
                    true
                },
                controlRequestsAllowed = { false },
            ),
        )
        backgroundScope.launch { host.run() }
        events.send(ShareEvent.Viewers(1, listOf("viewer@test")))
        events.send(ShareEvent.Data(codec.seal(key, ShareFrame.ControlRequest(1), ShareDirection.GUEST_TO_HOST)))
        events.send(ShareEvent.Data(codec.seal(key, ShareFrame.Input(byteArrayOf(42), 1, 1), ShareDirection.GUEST_TO_HOST)))
        runCurrent()
        assertTrue(ShareFrame.ControlPolicy(false) in sent)
        assertFalse(asked)
        assertTrue(typed.isEmpty())
    }

    @Test
    fun `viewer clears pending on a read-only policy and ignores later grants`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        val codec = SessionShareCodec(crypto, "production")
        val events = Channel<ShareEvent>(Channel.UNLIMITED)
        var sends = 0
        var requestId = 0L
        val channel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) {
                sends++
                requestId = (codec.open(key, frame, ShareDirection.GUEST_TO_HOST) as ShareFrame.ControlRequest).sender
            }
            override suspend fun receive(): ShareEvent? = events.receiveCatching().getOrNull()
            override suspend fun close() { events.close() }
        }
        val viewer = SharedSessionViewer(codec, key, channel, backgroundScope)
        backgroundScope.launch { viewer.output.collect {} }
        runCurrent()
        viewer.requestControl() // Legacy hosts still receive requests, but cannot confirm admission.
        assertFalse(viewer.controlRequestPending.value)
        events.send(ShareEvent.Data(codec.seal(key, ShareFrame.ControlRequestAccepted(requestId), ShareDirection.HOST_TO_GUEST)))
        runCurrent()
        assertTrue(viewer.controlRequestPending.value)
        for (frame in listOf(ShareFrame.ControlPolicy(false), ShareFrame.ControlState(true))) {
            events.send(ShareEvent.Data(codec.seal(key, frame, ShareDirection.HOST_TO_GUEST)))
        }
        runCurrent()
        assertFalse(viewer.controlRequestsAllowed.value)
        assertFalse(viewer.controlRequestPending.value)
        assertFalse(viewer.controlGranted.value)
        viewer.requestControl()
        assertEquals(1, sends, "a production request must not be sent")
    }

    @Test
    fun `joining while view-only does not announce a refusal to an existing requester`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        val codec = SessionShareCodec(crypto, "normal")
        val events = Channel<ShareEvent>(Channel.UNLIMITED)
        val sent = mutableListOf<ShareFrame?>()
        val channel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) { sent += codec.open(key, frame, ShareDirection.HOST_TO_GUEST) }
            override suspend fun receive(): ShareEvent? = events.receiveCatching().getOrNull()
            override suspend fun close() { events.close() }
        }
        var asked = false
        val host = SessionShareHost(
            codec, key, channel, MutableSharedFlow(), {},
            SessionShareHost.Callbacks(
                geometry = { ShareFrame.Resize(80, 24) },
                allowInput = { false },
                onViewers = {},
                onControlRequest = {
                    asked = true
                    true
                },
            ),
        )
        backgroundScope.launch { host.run() }
        events.send(ShareEvent.Data(codec.seal(key, ShareFrame.ControlRequest(1), ShareDirection.GUEST_TO_HOST)))
        events.send(ShareEvent.Viewers(2, listOf("first@test", "second@test")))
        runCurrent()
        assertTrue(asked)
        assertTrue(ShareFrame.ControlPolicy(true) in sent)
        assertFalse(sent.any { it is ShareFrame.ControlState }, "a join is not an answer to a pending request")
    }

    @Test
    fun `malformed and unknown policy frames are dropped`() {
        assertNull(decodeShareFrame(byteArrayOf(8)))
        assertNull(decodeShareFrame(byteArrayOf(8, 2)))
        assertNull(decodeShareFrame(byteArrayOf(8, 1, 0)))
        assertNull(decodeShareFrame(byteArrayOf(99, 1)))
        assertEquals(ShareFrame.ControlPolicy(true), decodeShareFrame(byteArrayOf(8, 1)))
    }
}
