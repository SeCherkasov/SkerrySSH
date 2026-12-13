package app.skerry.ui.sync

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import app.skerry.ui.desktop.onField
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.desktop.withOfflineCoordinator
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.sync_back
import app.skerry.ui.generated.resources.sync_cancel
import app.skerry.ui.generated.resources.sync_field_account
import app.skerry.ui.generated.resources.sync_field_master_password
import app.skerry.ui.generated.resources.sync_field_pairing_code
import app.skerry.ui.generated.resources.sync_field_server_url
import app.skerry.ui.generated.resources.sync_insecure_url_warning
import app.skerry.ui.generated.resources.sync_storage_server_title
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real common UI at desktop and phone sizes. The fake client refuses all credential requests. */
@OptIn(ExperimentalTestApi::class)
class EndpointWarningFormsTest {
    @Test
    fun `desktop manual setup updates warnings and cancel leaves sync untouched`() = withOfflineCoordinator { sync ->
        var showing by mutableStateOf(true)
        runForm({ if (showing) SyncSetupDialog(sync) { showing = false } }) {
            checkSyncUrls()
            onField(Res.string.sync_field_account).performTextReplacement("synthetic-account")
            onField(Res.string.sync_field_master_password).performTextReplacement("synthetic-password")
            onNodeWithText(string(Res.string.sync_cancel)).performClick()
            waitForIdle()
            assertTrue(!showing)
            assertNull(sync.savedConfig)
            assertEquals(SyncStatus.Disabled, sync.status.value)
        }
    }

    @Test
    fun `phone manual setup updates warnings and back leaves sync untouched`() = withOfflineCoordinator { sync ->
        runForm({ Box(Modifier.size(390.dp, 844.dp)) { SyncOnboardingScreen(sync, onDone = {}) } }) {
            onNodeWithText(string(Res.string.sync_storage_server_title)).performClick()
            checkSyncUrls()
            onField(Res.string.sync_field_account).performTextReplacement("synthetic-account")
            onField(Res.string.sync_field_master_password).performTextReplacement("synthetic-password")
            onNodeWithText(string(Res.string.sync_back)).performClick()
            waitForIdle()
            onField(Res.string.sync_field_server_url).assertDoesNotExist()
            assertNull(sync.savedConfig)
            assertEquals(SyncStatus.Disabled, sync.status.value)
        }
    }

    @Test
    fun `desktop pairing updates encoded endpoint warnings and back cancels`() = checkPairing(phone = false)

    @Test
    fun `phone pairing updates encoded endpoint warnings and back cancels`() = checkPairing(phone = true)

    private fun checkPairing(phone: Boolean) = withOfflineCoordinator { sync ->
        var showing by mutableStateOf(true)
        runForm({
            Box(Modifier.size(if (phone) 390.dp else 1024.dp, 844.dp)) {
                if (showing) PairingJoinScreen(sync, onBack = { showing = false }, onDone = {})
            }
        }) {
            listOf(
                "http://sync.example.com/base" to true,
                "https://sync.example.com/base" to false,
                "http://localhost/base" to true,
                "http://127.0.0.1:8080/base" to true,
                "http://[::1]/base" to true,
                // Unsupported spelling is rejected before a claim, rather than silently accepted.
                "HTTP://localhost/base" to false,
            ).forEach { (endpoint, warns) ->
                val qrPayload = PairingPayload(endpoint, "synthetic-code", ByteArray(32) { 1 }).encode()
                onField(Res.string.sync_field_pairing_code).performTextReplacement(qrPayload)
                checkWarning(warns)
            }
            onField(Res.string.sync_field_pairing_code).performTextReplacement("malformed QR")
            checkWarning(false)
            onNodeWithText(string(Res.string.sync_back)).performClick()
            waitForIdle()
            assertTrue(!showing)
            assertNull(sync.savedConfig)
            assertEquals(SyncStatus.Disabled, sync.status.value)
        }
    }

    private fun ComposeUiTest.checkSyncUrls() {
        listOf(
            "http://sync.example.com/base" to true,
            "https://sync.example.com/base" to false,
            "HTTP://sync.example.com/base" to true,
            "http://localhost/base" to true,
            "HTTP://localhost/base" to true,
            "http://127.0.0.1:8080/base" to true,
            "http://[::1]/base" to true,
            "HTTPS://sync.example.com/base" to false,
        ).forEach { (endpoint, warns) ->
            onField(Res.string.sync_field_server_url).performTextReplacement(endpoint)
            checkWarning(warns)
        }
    }

    private fun ComposeUiTest.checkWarning(warns: Boolean) {
        waitForIdle()
        val warning = onNodeWithText(string(Res.string.sync_insecure_url_warning), useUnmergedTree = true)
        if (warns) warning.assertExists() else warning.assertDoesNotExist()
    }
}
