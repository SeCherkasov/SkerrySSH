package app.skerry.ui.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClipboardPrivacyRegressionTest {
    @Test
    fun `clipboard transfer starts disabled and requires explicit opt in`() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val session = FakeRemoteDesktop()
        val screen = RemoteDesktopScreenState(session, scope)
        try {
            assertFalse(screen.clipboardShared, "a new remote desktop must not opt in to clipboard transfer")
            screen.onLocalClipboard("private text")
            assertTrue(session.clipboard.isEmpty())
            screen.toggleClipboardShared()
            assertTrue(screen.clipboardShared)
            screen.onLocalClipboard("explicit send")
            assertTrue(session.clipboard == listOf("explicit send"))
        } finally {
            scope.cancel()
        }
    }
}
