package app.skerry.ui.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import app.skerry.ui.app.UiTags
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.settings_ai_field_endpoint

/** Same edits on both real AI forms, without saving, refreshing models or sending a prompt. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.checkAiEndpointWarnings() {
    listOf(
        "http://api.example.com/v1" to true,
        "https://api.example.com/v1" to false,
        "HTTP://api.example.com/v1" to true,
        "http://localhost/v1" to false,
        "HTTP://localhost/v1" to false,
        "Http://LOCALHOST:11434/v1" to false,
        "HTTP://127.0.0.1:1234/v1" to false,
        "HTTP://[::1]/v1" to false,
        "http://localhost.attacker.example/v1" to true,
        "HTTPS://api.example.com/v1" to false,
    ).forEach { (endpoint, warns) ->
        onField(Res.string.settings_ai_field_endpoint).performTextReplacement(endpoint)
        waitForIdle()
        val warning = onNodeWithTag(UiTags.AI_INSECURE_ENDPOINT, useUnmergedTree = true)
        if (warns) warning.assertExists() else warning.assertDoesNotExist()
    }
}
