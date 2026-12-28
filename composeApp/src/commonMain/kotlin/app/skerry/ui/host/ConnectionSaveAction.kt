package app.skerry.ui.host

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalFocusManager
import app.skerry.ui.app.LocalCredentials
import app.skerry.ui.app.LocalHosts
import app.skerry.ui.app.LocalVault
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.conn_refresh_failed
import app.skerry.ui.generated.resources.conn_save_changes
import app.skerry.ui.generated.resources.conn_save_failed
import app.skerry.ui.generated.resources.ftail_fkey_refresh
import app.skerry.ui.generated.resources.settings_ai_refreshing
import app.skerry.ui.generated.resources.sftp_edit_saving
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal class ConnectionSaveAction(
    val label: String,
    val enabled: Boolean,
    val editable: Boolean,
    val error: String?,
    val onDismiss: () -> Unit,
    val onClick: () -> Unit,
)

/** Scope follows the form, so a save cannot select a host or dismiss a different editor. */
@Composable
internal fun rememberConnectionSave(
    form: NewConnectionFormState,
    editId: String?,
    newLabel: StringResource,
    flushTags: () -> Unit,
    dismiss: () -> Unit,
    onSaved: (String) -> Unit = {},
): ConnectionSaveAction {
    val hosts = LocalHosts.current
    val credentials = LocalCredentials.current
    val vault = LocalVault.current
    return key(form, hosts, credentials, vault) {
        val scope = rememberCoroutineScope()
        val focus = LocalFocusManager.current
        val save = remember { hosts?.let { ConnectionSave(it, credentials, vault) } }
        val refresh = save?.committed == true
        val label = when {
            save?.busy == true -> if (refresh) Res.string.settings_ai_refreshing else Res.string.sftp_edit_saving
            refresh -> Res.string.ftail_fkey_refresh
            editId != null -> Res.string.conn_save_changes
            else -> newLabel
        }
        val error = when {
            save?.failed != true -> null
            refresh -> stringResource(Res.string.conn_refresh_failed)
            else -> stringResource(Res.string.conn_save_failed)
        }
        ConnectionSaveAction(
            label = stringResource(label),
            enabled = save?.canSubmit(form) ?: true,
            editable = save?.editable ?: true,
            error = error,
            onDismiss = {
                // Stop a queued save immediately, before the next frame disposes this form.
                scope.coroutineContext.cancelChildren()
                dismiss()
            },
        ) {
            if (save == null) {
                dismiss()
            } else if (save.canSubmit(form)) {
                // End the IME session immediately, before recomposition removes the editor.
                focus.clearFocus(force = true)
                if (!save.committed) flushTags()
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    save.submit(form, editId)?.let { id ->
                        onSaved(id)
                        dismiss()
                    }
                }
            }
        }
    }
}
