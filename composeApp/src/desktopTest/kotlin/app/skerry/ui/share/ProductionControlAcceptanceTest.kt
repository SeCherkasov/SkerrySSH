package app.skerry.ui.share

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.text.font.FontFamily
import app.skerry.ui.design.DesignFonts
import app.skerry.ui.design.LocalFonts
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import app.skerry.ui.app.LocalSharedSessions
import app.skerry.ui.theme.SkerryTheme
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class ProductionControlAcceptanceTest {
    @Test
    fun `production viewer is told input is unavailable instead of waiting for control`() = runDesktopComposeUiTest {
        val fixture = ViewerControlFixture(production = true)
        try {
            setContent {
                SkerryTheme {
                    CompositionLocalProvider(
                        LocalFonts provides DesignFonts(FontFamily.Default, FontFamily.Monospace, FontFamily.Default),
                        LocalSharedSessions provides fixture.directory,
                    ) {
                        ShareSessionButton(fixture.session, null, emptyList(), fixture.request)
                    }
                }
            }
            runOnIdle { fixture.request.raise() }

            onNodeWithText("Production session: viewers can only watch").assertExists()
            onNodeWithText("Request control").assertDoesNotExist()
            onNodeWithText("Requested…").assertDoesNotExist()
        } finally {
            fixture.close()
        }
    }
}
