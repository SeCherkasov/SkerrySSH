package app.skerry.ui.host

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.skerry.shared.ssh.SshConfigParseResult
import app.skerry.ui.app.DesktopDesignState
import app.skerry.ui.app.LocalCredentials
import app.skerry.ui.app.LocalVault
import app.skerry.ui.app.LocalHosts
import app.skerry.ui.design.CancelButton
import app.skerry.ui.design.HLine
import app.skerry.ui.design.IconBtn
import app.skerry.ui.design.ModalScrim
import app.skerry.ui.design.PrimaryButton
import app.skerry.ui.design.Sym
import app.skerry.ui.design.Txt
import app.skerry.ui.design.consumeClicks
import app.skerry.ui.theme.Skerry
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.shell_tip_close
import app.skerry.ui.generated.resources.conn_cancel
import app.skerry.ui.generated.resources.conn_import_keys_note
import app.skerry.ui.generated.resources.conn_import_button
import app.skerry.ui.generated.resources.conn_import_empty
import app.skerry.ui.generated.resources.conn_import_select_all
import app.skerry.ui.generated.resources.conn_import_skipped
import app.skerry.ui.generated.resources.conn_import_subtitle
import app.skerry.ui.generated.resources.conn_import_title
import app.skerry.ui.generated.resources.conn_ssh_import_failed
import app.skerry.ui.sync.SyncFormError
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.platform.testTag
import app.skerry.ui.app.UiTags

/**
 * Preview-and-select modal for importing hosts parsed from an `ssh_config` file. Shows every parsed
 * host with a checkbox (all selected by default), a select-all toggle, and any parser warnings, then
 * creates the chosen profiles via [SshConfigImportEdit.submit]. Rendered at the desktop
 * app root while [DesktopDesignState.sshImport] is non-null; the picking/parsing happens beforehand
 * (see [pickAndParseSshConfig]) so this modal only handles selection.
 */
@Composable
fun SshConfigImportModal(state: DesktopDesignState, result: SshConfigParseResult) {
    val hosts = LocalHosts.current
    val credentials = LocalCredentials.current
    val vault = LocalVault.current
    val scope = rememberCoroutineScope()
    val edit = remember(result, hosts, credentials, vault) { SshConfigImportEdit(hosts, credentials, vault) }
    val dismiss = { if (!edit.busy) state.closeSshImport() }
    val defaultUser = remember { localOsUserName() }
    var selected by remember(result) { mutableStateOf(result.hosts.map { it.alias }.toSet()) }
    val allSelected = result.hosts.isNotEmpty() && selected.size == result.hosts.size

    ModalScrim(onDismiss = dismiss) {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(20.dp)
                .heightIn(max = 680.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Skerry.colors.surfaceDeep)
                .border(1.dp, Skerry.colors.cyan14, RoundedCornerShape(12.dp))
                .consumeClicks(),
        ) {
            Box(Modifier.fillMaxWidth().padding(start = 26.dp, end = 26.dp, top = 22.dp, bottom = 14.dp)) {
                Column {
                    Txt(stringResource(Res.string.conn_import_title), color = Skerry.colors.text, size = 18.sp, weight = FontWeight.SemiBold, letterSpacing = (-0.2).sp)
                    Txt(stringResource(Res.string.conn_import_subtitle), color = Skerry.colors.dim, size = 12.5.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 6.dp))
                }
                IconBtn("close", label = stringResource(Res.string.shell_tip_close), onClick = dismiss, modifier = Modifier.align(Alignment.TopEnd))
            }
            HLine()

            if (result.hosts.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 40.dp), contentAlignment = Alignment.Center) {
                    Txt(stringResource(Res.string.conn_import_empty), color = Skerry.colors.dim, size = 13.sp)
                }
            } else {
                Row(
                    Modifier
                        .fillMaxWidth()
                        // toggleable, not clickable: the tick is a Sym glyph, which clears its own
                        // semantics, so the row is what carries the checked state (issue #228).
                        .toggleable(value = allSelected, enabled = edit.canChangeSelection, role = Role.Checkbox) {
                            selected = if (allSelected) emptySet() else result.hosts.map { it.alias }.toSet()
                        }
                        .padding(horizontal = 26.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SshImportCheck(allSelected)
                    Txt(stringResource(Res.string.conn_import_select_all), color = Skerry.colors.dim, size = 12.sp, weight = FontWeight.Medium)
                }
                HLine()
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(result.hosts) { host ->
                        val isSelected = host.alias in selected
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .toggleable(value = isSelected, enabled = edit.canChangeSelection, role = Role.Checkbox) {
                                    selected = if (isSelected) selected - host.alias else selected + host.alias
                                }
                                .background(if (isSelected) Skerry.colors.cyan10 else androidx.compose.ui.graphics.Color.Transparent)
                                .padding(horizontal = 26.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            SshImportCheck(isSelected)
                            Column(Modifier.weight(1f)) {
                                Txt(host.alias, color = Skerry.colors.text, size = 13.sp, weight = FontWeight.Medium)
                                Txt(sshImportHostSummary(host), color = Skerry.colors.faint, size = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (result.warnings.isNotEmpty()) {
                    HLine()
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Sym("info", size = 14.sp, color = Skerry.colors.faint)
                        Txt(stringResource(Res.string.conn_import_skipped), color = Skerry.colors.faint, size = 11.5.sp)
                    }
                }
            }

            SyncFormError(if (edit.failed) stringResource(Res.string.conn_ssh_import_failed) else null)
            HLine()
            Row(
                Modifier.fillMaxWidth().background(Skerry.colors.shade15).padding(horizontal = 26.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Says what the import does with keys before it does it: profiles alone would be a
                // surprise-free import, credentials appearing in the vault would not.
                if (result.hosts.any { !it.identityFile.isNullOrBlank() }) {
                    Txt(stringResource(Res.string.conn_import_keys_note), color = Skerry.colors.faint, size = 11.sp, modifier = Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                CancelButton(stringResource(Res.string.conn_cancel), onClick = dismiss, modifier = Modifier.testTag(UiTags.FORM_CANCEL))
                PrimaryButton(
                    stringResource(Res.string.conn_import_button, selected.size),
                    onClick = {
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            if (edit.submit(result.hosts, selected, defaultUser)) state.closeSshImport()
                        }
                    },
                    icon = "download",
                    enabled = selected.isNotEmpty() && !edit.busy,
                    modifier = Modifier.testTag(UiTags.FORM_SAVE),
                )
            }
        }
    }
}
