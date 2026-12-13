package app.skerry.ui.connection

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import app.skerry.shared.host.Host
import app.skerry.shared.ssh.ConnectionType
import app.skerry.ui.app.UiTags
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.term_connect
import app.skerry.ui.mobile.MobilePasswordSheet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #497: both layouts must pass an explicit empty VNC password to the existing None-auth callback. */
@OptIn(ExperimentalTestApi::class)
class AcceptanceVncPasswordTest {
    @Test fun desktopAllowsEmptyVncButton() = submit(mobile = false, ime = false)
    @Test fun desktopAllowsEmptyVncKeyboard() = submit(mobile = false, ime = true)
    @Test fun mobileAllowsEmptyVncButton() = submit(mobile = true, ime = false)
    @Test fun mobileAllowsEmptyVncKeyboard() = submit(mobile = true, ime = true)
    @Test fun desktopPreservesSuppliedVncPassword() = submit(false, false, "vnc-password")
    @Test fun mobilePreservesSuppliedVncPassword() = submit(true, false, "vnc-password")

    private fun submit(mobile: Boolean, ime: Boolean, password: String = "") {
        var submitted: String? = null
        runForm({
            if (mobile) MobilePasswordSheet(VNC, onDismiss = {}, onConnect = { submitted = it })
            else DesktopPasswordDialog(VNC, onDismiss = {}, onConnect = { submitted = it })
        }) {
            if (password.isNotEmpty()) onNode(hasSetTextAction()).performTextInput(password)
            if (ime) onNode(hasSetTextAction()).performImeAction()
            else if (mobile) onNodeWithText(string(Res.string.term_connect)).performClick()
            else onNodeWithTag(UiTags.FORM_SAVE).performClick()
            waitForIdle()
        }
        assertEquals(password, submitted)
    }

    @Test fun emptySshKeyboardStillDoesNotConnect() {
        for (mobile in listOf(false, true)) {
            var submitted: String? = null
            runForm({
                val ssh = VNC.copy(connectionType = ConnectionType.SSH, username = "root")
                if (mobile) MobilePasswordSheet(ssh, onDismiss = {}, onConnect = { submitted = it })
                else DesktopPasswordDialog(ssh, onDismiss = {}, onConnect = { submitted = it })
            }) { onNode(hasSetTextAction()).performImeAction() }
            assertNull(submitted)
        }
    }

    @Test fun cancellingVncDoesNotConnect() {
        var submitted: String? = null
        var dismissed = false
        runForm({ DesktopPasswordDialog(VNC, onDismiss = { dismissed = true }, onConnect = { submitted = it }) }) {
            onNodeWithTag(UiTags.FORM_CANCEL).performClick()
        }
        assertEquals(true, dismissed)
        assertNull(submitted)
    }
}

private val VNC = Host("vnc", "Passwordless VNC", "127.0.0.1", 18590, "", connectionType = ConnectionType.VNC)
