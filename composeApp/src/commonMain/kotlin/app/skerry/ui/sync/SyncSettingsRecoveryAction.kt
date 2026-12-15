package app.skerry.ui.sync

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.skerry.shared.sync.SyncSettings
import app.skerry.ui.design.GhostButton
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.sync_settings_save_both_off
import org.jetbrains.compose.resources.stringResource

/** Explicit recovery when both conservative display values are already off. */
@Composable
fun SyncSettingsRecoveryAction(sync: SyncCoordinator) {
    GhostButton(
        stringResource(Res.string.sync_settings_save_both_off),
        onClick = { sync.setSyncSettings(SyncSettings(syncHosts = false, syncSnippets = false)) },
        modifier = Modifier.padding(top = 12.dp),
    )
}
