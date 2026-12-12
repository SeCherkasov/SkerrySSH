package app.skerry.ui.host

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.LaunchedEffect
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.shell_group_rename_title
import app.skerry.ui.generated.resources.shell_group_new_title
import app.skerry.ui.generated.resources.shell_group_rename_subtitle
import app.skerry.ui.generated.resources.shell_group_new_subtitle
import app.skerry.ui.generated.resources.shell_group_name_placeholder
import app.skerry.ui.generated.resources.shell_group_delete
import app.skerry.ui.generated.resources.shell_cancel
import app.skerry.ui.generated.resources.shell_save
import app.skerry.ui.generated.resources.shell_create
import org.jetbrains.compose.resources.stringResource
import app.skerry.ui.design.CancelButton
import app.skerry.ui.design.LocalFonts
import app.skerry.ui.design.fieldFocus
import app.skerry.ui.design.rememberFieldDraft
import app.skerry.ui.design.ModalScrim
import app.skerry.ui.design.PrimaryButton
import app.skerry.ui.design.Txt
import app.skerry.ui.design.consumeClicks
import app.skerry.ui.theme.Skerry
import androidx.compose.ui.platform.testTag
import app.skerry.shared.text.MAX_GROUP_LENGTH
import app.skerry.shared.text.capText
import app.skerry.shared.text.normalizeGroup
import app.skerry.ui.app.UiTags
import app.skerry.ui.design.fieldName

/**
 * Dialog for creating/renaming a group: a name field plus buttons. [onDelete] != null means edit
 * mode (shows a "Delete group" button that un-files the group's records without deleting them). Save
 * is disabled when the name is empty. Styled as a scrim + card, matching
 * [DesktopDeleteHostDialog]/[ConfirmActionDialog].
 *
 * The snippet and runbook libraries open the same dialog from their folder headers, so what a rename
 * carries with it is said by [renameSubtitle] rather than hardcoded to hosts.
 */
@Composable
fun GroupDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onDelete: (() -> Unit)?,
    renameSubtitle: String = stringResource(Res.string.shell_group_rename_subtitle),
    busy: Boolean = false,
    error: String? = null,
) {
    val editing = onDelete != null
    var name by remember { mutableStateOf(initialName) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // Renaming opens on the old name, autofocused: select it so typing replaces it instead of
    // landing in front of it. Creating starts empty and has nothing to select.
    val draft = rememberFieldDraft(name, selectAllOnFocus = editing && name == initialName)
    // Canonical before it leaves the dialog, as for every other folder name: the same string goes to
    // `Host.group` in the vault and to the side channel of empty/collapsed groups, and a name that
    // reached them in two forms would draw as two folders no one can tell apart.
    val canonical = normalizeGroup(name)
    val save: () -> Unit = { if (!busy && canonical != null) onSave(canonical) }
    ModalScrim(onDismiss = onDismiss) {
        Column(
            Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .padding(20.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Skerry.colors.surfaceDeep)
                .border(1.dp, Skerry.colors.cyan14, RoundedCornerShape(12.dp))
                .consumeClicks()
                .padding(26.dp),
        ) {
            Txt(
                if (editing) stringResource(Res.string.shell_group_rename_title) else stringResource(Res.string.shell_group_new_title),
                color = Skerry.colors.text, size = 16.sp, weight = FontWeight.SemiBold, letterSpacing = (-0.2).sp,
            )
            Txt(
                if (editing) renameSubtitle else stringResource(Res.string.shell_group_new_subtitle),
                color = Skerry.colors.dim, size = 12.5.sp, lineHeight = 18.sp,
                modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
            )
            // Border/placeholder live in decorationBox + fillMaxWidth so a click anywhere in the
            // field places the caret.
            BasicTextField(
                value = draft.textFieldValue(name),
                readOnly = busy,
                onValueChange = { draft.accept(it, name) { name = capText(it, MAX_GROUP_LENGTH) } },
                singleLine = true,
                textStyle = TextStyle(color = Skerry.colors.text, fontSize = 13.sp, fontFamily = LocalFonts.current.ui),
                cursorBrush = SolidColor(Skerry.colors.cyan),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save() }),
                // Named from the placeholder: it is the field's only caption and it goes on the
                // first keystroke, leaving a tagged but nameless box. Same as the connect dialogs'.
                modifier = Modifier.fillMaxWidth().focusRequester(focus).fieldFocus(draft)
                    .fieldName(fallback = stringResource(Res.string.shell_group_name_placeholder))
                    .testTag(UiTags.FORM_FIELD),
                decorationBox = { inner ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(7.dp))
                            .background(Skerry.colors.card)
                            .border(1.dp, Skerry.colors.line, RoundedCornerShape(7.dp))
                            .padding(horizontal = 11.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.fillMaxWidth()) {
                            if (name.isEmpty()) Txt(stringResource(Res.string.shell_group_name_placeholder), color = Skerry.colors.faint, size = 13.sp)
                            inner()
                        }
                    }
                },
            )
            app.skerry.ui.sync.SyncFormError(error)
            Row(
                Modifier.fillMaxWidth().padding(top = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onDelete != null) {
                    Box(Modifier.clip(RoundedCornerShape(7.dp)).clickable(enabled = !busy, onClick = onDelete).padding(horizontal = 14.dp, vertical = 9.dp)) {
                        Txt(stringResource(Res.string.shell_group_delete), color = Skerry.colors.sunset, size = 12.5.sp)
                    }
                }
                Box(Modifier.weight(1f))
                CancelButton(stringResource(Res.string.shell_cancel), onClick = onDismiss, modifier = Modifier.testTag(UiTags.FORM_CANCEL))
                PrimaryButton(
                    if (editing) stringResource(Res.string.shell_save) else stringResource(Res.string.shell_create),
                    onClick = save,
                    enabled = !busy && canonical != null,
                    modifier = Modifier.testTag(UiTags.FORM_SAVE),
                )
            }
        }
    }
}
