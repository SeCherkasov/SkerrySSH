package app.skerry.shared.share

import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ViewerControlStateTest {
    @Test
    fun `grant and revoke consume pending without any panel observing the grant`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val key = crypto.newDataKey()
        val codec = SessionShareCodec(crypto, "control")
        val events = Channel<ShareEvent>(Channel.UNLIMITED)
        val channel = object : ShareChannel {
            override suspend fun send(frame: ByteArray) {
                val request = codec.open(key, frame, ShareDirection.GUEST_TO_HOST) as ShareFrame.ControlRequest
                events.send(ShareEvent.Data(codec.seal(key, ShareFrame.ControlRequestAccepted(request.sender), ShareDirection.HOST_TO_GUEST)))
            }
            override suspend fun receive(): ShareEvent? = events.receiveCatching().getOrNull()
            override suspend fun close() { events.close() }
        }
        val viewer = SharedSessionViewer(codec, key, channel, backgroundScope)
        backgroundScope.launch { viewer.output.collect {} }
        runCurrent()
        viewer.requestControl()
        runCurrent()
        assertTrue(viewer.controlRequestPending.value)
        for (granted in listOf(true, false)) {
            events.send(ShareEvent.Data(codec.seal(key, ShareFrame.ControlState(granted), ShareDirection.HOST_TO_GUEST)))
        }
        runCurrent()
        assertFalse(viewer.controlGranted.value)
        assertFalse(viewer.controlRequestPending.value)
        viewer.requestControl()
        runCurrent()
        assertTrue(viewer.controlRequestPending.value)
        viewer.close()
        assertFalse(viewer.controlRequestPending.value)
    }

    @Test
    fun `cancelled request clears pending and propagates cancellation`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        val channel = object : ShareChannel {
            override suspend fun send(frame: ByteArray): Unit = throw CancellationException("cancelled")
            override suspend fun receive(): ShareEvent? = null
            override suspend fun close() = Unit
        }
        val viewer = SharedSessionViewer(SessionShareCodec(crypto, "control"), crypto.newDataKey(), channel, backgroundScope)
        assertFailsWith<CancellationException> { viewer.requestControl() }
        assertFalse(viewer.controlRequestPending.value)
    }
}
