package app.skerry.ui.host

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import app.skerry.ui.app.LocalHosts
import app.skerry.ui.app.LocalVault
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.conn_group_update_failed
import app.skerry.ui.mobile.MobileGroupRenameDialog
import app.skerry.ui.vault.VaultCatalogReload
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Keep the draft and the originating dialog alive until the batch and catalog refresh finish. */
@Composable
internal fun HostGroupDialog(
    initialName: String,
    mobile: Boolean,
    onDismiss: () -> Unit,
    folders: VaultCatalogReload? = null,
    onCommitted: (String?) -> Unit,
) {
    val hosts = LocalHosts.current
    val vault = LocalVault.current
    key(initialName, hosts, vault, folders) {
        val scope = rememberCoroutineScope()
        val edit = remember { HostGroupEdit(hosts, vault, folders) }
        DisposableEffect(edit) { onDispose(edit::close) }
        val dismiss = { if (!edit.busy) onDismiss() }
        val submit: (String?) -> Unit = { target ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (edit.submit(initialName, target)) onCommitted(target)
            }
        }
        val error = if (edit.failed) stringResource(Res.string.conn_group_update_failed) else null
        if (mobile) {
            MobileGroupRenameDialog(initialName, dismiss, submit, { submit(null) }, busy = edit.busy, error = error)
        } else {
            GroupDialog(initialName, dismiss, submit, { submit(null) }, busy = edit.busy, error = error)
        }
    }
}
