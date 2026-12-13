package app.skerry.ui.share

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ViewerControlRetryTest {
    @Test
    fun `request immediately after grant and revoke stays available until the host admits it`() {
        val fixture = ViewerControlFixture(production = false)
        try {
            runBlocking { fixture.viewer.requestControl() }
            assertTrue(fixture.viewer.controlRequestPending.value)
            fixture.host.answerControlRequest(true)
            fixture.host.setInputAllowed(false)
            runBlocking { fixture.viewer.requestControl() }
            assertFalse((fixture.host.state as ShareUiState.Live).controlRequestPending)
            assertFalse(fixture.viewer.controlRequestPending.value)
            fixture.clock += CONTROL_PROMPT_FLOOR
            runBlocking { fixture.viewer.requestControl() }
            assertTrue((fixture.host.state as ShareUiState.Live).controlRequestPending)
            assertTrue(fixture.viewer.controlRequestPending.value)
            fixture.host.answerControlRequest(true)
            assertTrue(fixture.viewer.controlGranted.value)
            assertFalse(fixture.viewer.controlRequestPending.value)
        } finally {
            fixture.close()
        }
    }
}
