package app.skerry.ui.mobile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.skerry.ui.app.UiTags
import app.skerry.ui.desktop.onField
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.shell_cancel
import app.skerry.ui.generated.resources.shell_forgot_password
import app.skerry.ui.generated.resources.shell_master_password
import app.skerry.ui.generated.resources.shell_not_now
import app.skerry.ui.generated.resources.shell_repeat_password
import app.skerry.ui.generated.resources.shell_reset_permanently
import app.skerry.ui.generated.resources.shell_use_biometrics
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class MobileLockScrollTest {
    @Test
    fun `both password fields and create are reachable above a landscape keyboard`() {
        for (scale in listOf(1f, 1.5f, 2f)) {
            var created = false
            shortScreen(scale, { MobileCreateScreen(null, onCreate = { _, _ -> created = true }) }) {
                onNodeWithTag(UiTags.FORM_SAVE).assertIsNotDisplayed()
                onField(Res.string.shell_master_password).performScrollTo().assertIsDisplayed().performTextInput(PASSWORD)
                onField(Res.string.shell_repeat_password).performScrollTo().assertIsDisplayed().performTextInput(PASSWORD)
                onNodeWithTag(UiTags.FORM_SAVE).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
                waitForIdle()
            }
            assertEquals(true, created, "font scale $scale")
        }
    }

    @Test
    fun `scrolling back from reset reaches unlock without invoking reset`() {
        val actions = mutableListOf<String>()
        shortScreen(2f, {
            MobileUnlockScreen(null, true, { actions += "unlock" }, { actions += "biometric" }, { actions += "reset" })
        }) {
            onField(Res.string.shell_master_password).performScrollTo().assertIsDisplayed().performTextInput(PASSWORD)
            onNodeWithText(string(Res.string.shell_forgot_password)).performScrollTo().assertIsDisplayed()
            onNodeWithTag(UiTags.FORM_SAVE).performScrollTo().assertIsDisplayed().performClick()
            waitForIdle()
        }
        assertEquals(listOf("unlock"), actions)
    }

    @Test
    fun `reset and biometric offer keep their exits reachable`() {
        shortScreen(2f, { MobileResetScreen(onConfirm = {}, onCancel = {}) }) {
            onNodeWithText(string(Res.string.shell_reset_permanently)).performScrollTo().assertIsDisplayed()
            onNodeWithText(string(Res.string.shell_cancel)).performScrollTo().assertIsDisplayed()
        }
        shortScreen(2f, { MobileBiometricOfferScreen(false, onEnable = {}, onSkip = {}) }) {
            onNodeWithText(string(Res.string.shell_use_biometrics)).performScrollTo().assertIsDisplayed()
            onNodeWithText(string(Res.string.shell_not_now)).performScrollTo().assertIsDisplayed()
        }
    }

    // Model the available height after insets. The desktop test host has no Android IME.
    private fun shortScreen(scale: Float, content: @Composable () -> Unit, body: ComposeUiTest.() -> Unit) =
        runForm({
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                Box(Modifier.size(720.dp, 160.dp)) { content() }
            }
        }, body)
}

private const val PASSWORD = "long-enough-master-password"
