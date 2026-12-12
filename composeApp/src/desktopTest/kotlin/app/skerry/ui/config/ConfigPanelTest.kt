package app.skerry.ui.config

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.skerry.shared.config.ConfigLibrary
import app.skerry.ui.desktop.EmptyVault
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.config_apply
import app.skerry.ui.generated.resources.config_review
import app.skerry.ui.generated.resources.settings_cancel
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ConfigPanelTest {
    @Test
    fun reviewRequiresAcknowledgmentAndAllowsDiscard() {
        val library = ConfigLibrary(EmptyVault)
        val files = library.export().toMutableMap()
        files["layout.toml"] = files.getValue("layout.toml").replace("groups = []", "groups = [\"New\"]")
        val plan = library.preview(files)
        var cancelled = false
        runForm(content = {
            ConfigReview(plan, onCancel = { cancelled = true }, onApply = { error("unexpected apply") })
        }) {
            onNodeWithText(string(Res.string.config_review)).assertExists()
            onNodeWithText(string(Res.string.config_apply)).assertIsNotEnabled()
            onNodeWithText(string(Res.string.settings_cancel)).performClick()
            runOnIdle { assertTrue(cancelled) }
        }
    }
}
