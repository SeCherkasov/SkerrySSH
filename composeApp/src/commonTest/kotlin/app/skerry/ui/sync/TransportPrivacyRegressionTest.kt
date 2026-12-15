package app.skerry.ui.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransportPrivacyRegressionTest {
    @Test
    fun `a nonlocal HTTP endpoint is not ready to receive credentials by default`() {
        assertFalse(SyncSetupForm("http://sync.example.org", "alice").canSubmit(12))
        assertTrue(SyncSetupForm("https://sync.example.org", "alice").canSubmit(12))
        assertTrue(SyncSetupForm("http://127.0.0.1:8080", "alice").canSubmit(12))
    }
}
