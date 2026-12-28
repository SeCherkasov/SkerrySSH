package app.skerry.ui.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.ui.app.UiTags
import app.skerry.ui.connection.FakeShellChannel
import app.skerry.ui.connection.FakeSshConnection
import app.skerry.ui.connection.FakeSshTransport
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.shell_forgot_password
import app.skerry.ui.generated.resources.shell_lock
import app.skerry.ui.generated.resources.shell_reset_confirm_placeholder
import app.skerry.ui.generated.resources.shell_reset_permanently
import app.skerry.ui.generated.resources.term_keyboard_input
import app.skerry.ui.vault.FakeVault
import app.skerry.ui.vault.RESET_CONFIRM_WORD
import app.skerry.ui.vault.ResetScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class DesktopVaultResetTest {
    @Test
    fun `resetting a locked vault closes its SSH tab and reverse search before entering a new vault`() {
        val vault = object : Vault by FakeVault(exists = true) {
            override fun privateRecordId(type: RecordType, identity: String) = identity
        }
        val connection = FakeSshConnection(FakeShellChannel())
        val transport = FakeSshTransport(connection)
        val hosts = seededHosts()
        var resetScope: ResetScope? = null
        runForm({
            WithTestLifecycle {
                // Let the app own the session manager, as it does on desktop.
                DesktopDesignApp(vault = vault, transport = transport, hosts = hosts, onVaultReset = {
                    resetScope = it
                    error("External cleanup failed after the vault was erased")
                })
            }
        }) {
            onNodeWithTag(UiTags.FORM_FIELD).performTextInput("original-master-password")
            press(UiTags.FORM_SAVE)
            awaitDesktop()
            onCatalog("vps-edge").performMouseInput { click() }
            onNodeWithTag(UiTags.FORM_FIELD).performTextInput("test")
            press(UiTags.FORM_SAVE)
            val input = string(Res.string.term_keyboard_input)
            waitUntil("SSH terminal opens", timeoutMillis = CROSS_THREAD_TIMEOUT_MS) {
                onAllNodesWithContentDescription(input).fetchSemanticsNodes().isNotEmpty()
            }
            onTab("vps-edge").assertIsDisplayed()
            onNodeWithContentDescription(input).performTextInput("pwd")
            onRoot().performKeyInput {
                pressKey(Key.Enter)
                withKeyDown(Key.CtrlLeft) { pressKey(Key.R) }
            }
            onNodeWithContentDescription(input).performTextInput("p")
            onNodeWithText("pwd").assertIsDisplayed()

            onNodeWithText(string(Res.string.shell_lock)).performClick()
            onNodeWithText(string(Res.string.shell_forgot_password)).performClick()
            assertFalse(connection.disconnected, "An ordinary lock must preserve the session")
            onNodeWithContentDescription(string(Res.string.shell_reset_confirm_placeholder, RESET_CONFIRM_WORD))
                .performTextInput(RESET_CONFIRM_WORD)
            onNodeWithText(string(Res.string.shell_reset_permanently)).assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(ResetScope.SecretsOnly, resetScope)

            val fields = onAllNodesWithTag(UiTags.FORM_FIELD)
            fields[0].performTextInput("replacement-master-password")
            fields[1].performTextInput("replacement-master-password")
            onNode(isToggleable()).performClick()
            press(UiTags.FORM_SAVE)
            awaitDesktop()
            onTab("vps-edge").assertDoesNotExist()
            onNodeWithContentDescription(input).assertDoesNotExist()
            onNodeWithText("pwd").assertDoesNotExist()
            waitUntil("old SSH transport disconnects", timeoutMillis = CROSS_THREAD_TIMEOUT_MS) {
                connection.disconnected
            }
        }
    }

    private fun ComposeUiTest.awaitDesktop() {
        waitUntil("desktop is unlocked", timeoutMillis = CROSS_THREAD_TIMEOUT_MS) {
            onAllNodesWithTag(UiTags.SESSION_TABS, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
