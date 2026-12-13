package app.skerry.shared.share

import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ViewerControlAdmissionTest {
    @Test
    fun `only a current request acknowledgement sets pending and never grants input`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        val codec = SessionShareCodec(crypto, "admission")
        val events = Channel<ShareEvent>(Channel.UNLIMITED)
        val requests = mutableListOf<ShareFrame.ControlRequest>()
        val channel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) {
                requests += assertIs<ShareFrame.ControlRequest>(codec.open(key, frame, ShareDirection.GUEST_TO_HOST))
            }
            override suspend fun receive(): ShareEvent? = events.receiveCatching().getOrNull()
            override suspend fun close() { events.close() }
        }
        val viewer = SharedSessionViewer(codec, key, channel, backgroundScope)
        backgroundScope.launch { viewer.output.collect {} }
        runCurrent()
        suspend fun deliver(frame: ShareFrame) {
            events.send(ShareEvent.Data(codec.seal(key, frame, ShareDirection.HOST_TO_GUEST)))
            runCurrent()
        }
        viewer.requestControl()
        val id = requests.single().sender
        assertFalse(viewer.controlRequestPending.value, "old hosts cannot confirm admission")
        viewer.requestControl() // Rapid retry while an ACK could already be in flight.
        assertEquals(id, requests.last().sender)
        deliver(ShareFrame.ControlRequestAccepted(id xor 1))
        assertFalse(viewer.controlRequestPending.value, "another viewer's ACK must not affect this one")
        deliver(ShareFrame.ControlRequestAccepted(id))
        assertTrue(viewer.controlRequestPending.value)
        assertFalse(viewer.controlGranted.value)
        val count = requests.size
        viewer.requestControl()
        assertEquals(count, requests.size, "double-clicking must not replace an admitted request")
        deliver(ShareFrame.ControlState(true))
        deliver(ShareFrame.ControlState(false))
        deliver(ShareFrame.ControlRequestAccepted(id))
        assertFalse(viewer.controlRequestPending.value, "late ACK must not revive the resolved request")
        viewer.requestControl()
        val nextId = requests.last().sender
        deliver(ShareFrame.ControlRequestAccepted(id))
        assertFalse(viewer.controlRequestPending.value)
        deliver(ShareFrame.ControlRequestAccepted(nextId))
        assertTrue(viewer.controlRequestPending.value)
        advanceTimeBy(CONTROL_REQUEST_LIFETIME)
        runCurrent()
        assertFalse(viewer.controlRequestPending.value)
        deliver(ShareFrame.ControlRequestAccepted(nextId))
        assertFalse(viewer.controlRequestPending.value)
        viewer.requestControl()
        assertTrue(requests.last().sender != nextId)
    }

    @Test
    fun `admission codec keeps legacy requests unchanged and rejects malformed acknowledgements`() {
        val request = encodeShareFrame(ShareFrame.ControlRequest(42))
        assertEquals(9, request.size)
        assertEquals(42, assertIs<ShareFrame.ControlRequest>(decodeShareFrame(request)).sender)
        val accepted = ShareFrame.ControlRequestAccepted(42)
        assertEquals(accepted, decodeShareFrame(encodeShareFrame(accepted)))
        assertNull(decodeShareFrame(byteArrayOf(9)))
        assertNull(decodeShareFrame(byteArrayOf(9, 1)))
        assertNull(decodeShareFrame(encodeShareFrame(accepted) + byteArrayOf(0)))
    }
}
