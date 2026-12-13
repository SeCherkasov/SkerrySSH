package app.skerry.ui.share

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ViewerControlHandshakeTest {
    @Test
    fun `refusal clears viewer pending while the host still rate limits another request`() {
        val fixture = ViewerControlFixture(production = false)
        try {
            runBlocking { fixture.viewer.requestControl() }
            assertTrue(fixture.viewer.controlRequestPending.value)
            assertTrue((fixture.host.state as ShareUiState.Live).controlRequestPending)
            fixture.host.answerControlRequest(false)
            assertFalse(fixture.viewer.controlRequestPending.value)
            runBlocking { fixture.viewer.requestControl() }
            assertFalse((fixture.host.state as ShareUiState.Live).controlRequestPending)
            assertFalse(fixture.viewer.controlRequestPending.value, "The host dropped the request during cooldown")
            fixture.clock += CONTROL_REASK_WINDOW
            runBlocking { fixture.viewer.requestControl() }
            assertTrue((fixture.host.state as ShareUiState.Live).controlRequestPending)
            fixture.host.answerControlRequest(true)
            assertTrue(fixture.viewer.controlGranted.value)
            assertFalse(fixture.viewer.controlRequestPending.value)
        } finally {
            fixture.close()
        }
    }
}
