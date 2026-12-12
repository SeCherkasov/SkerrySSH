package app.skerry.ui.config

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.skerry.shared.config.ConfigLibrary
import app.skerry.shared.config.ConfigPreview
import app.skerry.ui.app.LocalVault
import app.skerry.ui.design.CancelButton
import app.skerry.ui.design.CommandQuote
import app.skerry.ui.design.GhostButton
import app.skerry.ui.design.HLine
import app.skerry.ui.design.PrimaryButton
import app.skerry.ui.design.StatusAnnouncer
import app.skerry.ui.design.Toggle
import app.skerry.ui.design.Txt
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.config_after
import app.skerry.ui.generated.resources.config_applied
import app.skerry.ui.generated.resources.config_apply
import app.skerry.ui.generated.resources.config_before
import app.skerry.ui.generated.resources.config_busy
import app.skerry.ui.generated.resources.config_counts
import app.skerry.ui.generated.resources.config_export
import app.skerry.ui.generated.resources.config_failed
import app.skerry.ui.generated.resources.config_folder
import app.skerry.ui.generated.resources.config_hint
import app.skerry.ui.generated.resources.config_import
import app.skerry.ui.generated.resources.config_invalid
import app.skerry.ui.generated.resources.config_plain
import app.skerry.ui.generated.resources.config_record
import app.skerry.ui.generated.resources.config_refresh
import app.skerry.ui.generated.resources.config_review
import app.skerry.ui.generated.resources.config_same
import app.skerry.ui.generated.resources.config_saved
import app.skerry.ui.generated.resources.config_stale
import app.skerry.ui.generated.resources.config_title
import app.skerry.ui.generated.resources.config_trust
import app.skerry.ui.generated.resources.settings_cancel
import app.skerry.ui.sync.SyncCoordinator
import app.skerry.ui.theme.Skerry
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ConfigPanel(sync: SyncCoordinator) {
    val vault = LocalVault.current ?: return
    key(vault, sync) {
        val transfer = remember { ConfigTransfer(ConfigLibrary(vault), reload = sync::reloadLibrary) }
        val scope = rememberCoroutineScope()
        val pick = rememberConfigPicker { dir -> scope.launch { transfer.selected(dir) } }
        var exporting by remember { mutableStateOf(false) }
        val plan = transfer.preview
        val error = transfer.invalid
        val message = when {
            transfer.busy -> stringResource(Res.string.config_busy)
            error != null && error.file.isNotEmpty() -> stringResource(Res.string.config_invalid, error.file, error.line)
            transfer.status == TransferStatus.Saved -> stringResource(Res.string.config_saved)
            transfer.status == TransferStatus.Applied -> stringResource(Res.string.config_applied)
            transfer.status == TransferStatus.RefreshFailed -> stringResource(Res.string.config_refresh)
            transfer.status == TransferStatus.Unchanged -> stringResource(Res.string.config_same)
            transfer.status == TransferStatus.Stale -> stringResource(Res.string.config_stale)
            transfer.status == TransferStatus.Failed -> stringResource(Res.string.config_failed)
            plan != null -> stringResource(Res.string.config_review)
            else -> ""
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            HLine()
            Txt(stringResource(Res.string.config_title), weight = FontWeight.SemiBold)
            StatusAnnouncer(message)
            when {
                plan != null -> ConfigReview(plan, transfer::discard) { scope.launch { transfer.confirm() } }
                exporting -> {
                    Txt(stringResource(Res.string.config_plain), color = Skerry.colors.sunset)
                    PrimaryButton(stringResource(Res.string.config_folder), {
                        exporting = false
                        if (transfer.start(export = true)) pick()
                    })
                    CancelButton(stringResource(Res.string.settings_cancel), { exporting = false })
                }
                else -> {
                    Txt(stringResource(Res.string.config_hint), color = Skerry.colors.dim)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GhostButton(stringResource(Res.string.config_export), { exporting = true }, enabled = !transfer.busy)
                        GhostButton(stringResource(Res.string.config_import), {
                            if (transfer.start(export = false)) pick()
                        }, enabled = !transfer.busy)
                    }
                    if (message.isNotEmpty()) Txt(message)
                }
            }
        }
    }
}

@Composable
internal fun ConfigReview(plan: ConfigPreview, onCancel: () -> Unit, onApply: () -> Unit) {
    var accepted by remember(plan) { mutableStateOf(false) }
    val added = remember(plan) { plan.changes.count { it.before == null } }
    val removed = remember(plan) { plan.changes.count { it.after == null } }
    Txt(stringResource(Res.string.config_review), weight = FontWeight.SemiBold)
    Txt(stringResource(Res.string.config_counts, added, plan.changes.size - added - removed, removed))
    LazyColumn(Modifier.fillMaxWidth().height(260.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (change in plan.changes) {
            item(key = change.id) {
                HLine()
                Txt(stringResource(Res.string.config_record, change.file, change.id), weight = FontWeight.Medium)
            }
            change.before?.let { reviewValue(change.id, true, it) }
            change.after?.let { reviewValue(change.id, false, it) }
        }
    }
    val warning = stringResource(Res.string.config_trust)
    Txt(warning, color = Skerry.colors.sunset)
    Toggle(on = accepted, onToggle = { accepted = !accepted }, label = warning)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CancelButton(stringResource(Res.string.settings_cancel), onCancel)
        PrimaryButton(stringResource(Res.string.config_apply), onApply, enabled = accepted)
    }
}

// Keep each quote below the display cap even after escaping, and compose only visible chunks.
private fun LazyListScope.reviewValue(id: String, before: Boolean, text: String) {
    val size = 640
    fun boundary(index: Int): Int {
        val offset = minOf(index * size, text.length)
        return if (text.getOrNull(offset)?.isLowSurrogate() == true) offset - 1 else offset
    }
    items((text.length + size - 1) / size, key = { "$id/$before/$it" }) { index ->
        val label = stringResource(if (before) Res.string.config_before else Res.string.config_after)
        if (index == 0) Txt(label, color = Skerry.colors.dim)
        CommandQuote(text.substring(boundary(index), boundary(index + 1)), visibleLines = 10, label = label)
    }
}
