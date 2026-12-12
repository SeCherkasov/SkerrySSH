package app.skerry.ui.config

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.skerry.shared.config.ConfigError
import app.skerry.shared.config.ConfigLibrary
import app.skerry.shared.config.ConfigPreview
import app.skerry.shared.config.ConfigPreviewStaleException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class TransferStatus { Idle, Saved, Applied, Unchanged, Failed, RefreshFailed, Stale }

/** Main-thread state. A picker result is consumed once and belongs to the action that launched it. */
internal class ConfigTransfer(
    private val library: ConfigLibrary,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val reload: suspend () -> Unit,
) {
    private var exporting: Boolean? = null
    var busy by mutableStateOf(false)
        private set
    var preview by mutableStateOf<ConfigPreview?>(null)
        private set
    var status by mutableStateOf(TransferStatus.Idle)
        private set
    var invalid by mutableStateOf<ConfigError?>(null)
        private set

    fun start(export: Boolean): Boolean {
        if (busy || preview != null) return false
        busy = true
        exporting = export
        status = TransferStatus.Idle
        invalid = null
        return true
    }

    suspend fun selected(directory: ConfigDirectory?) {
        val export = exporting ?: return
        exporting = null
        perform {
            if (directory == null) return@perform
            if (export) {
                val files = withContext(dispatcher) { library.export() }
                directory.write(files)
                status = TransferStatus.Saved
            } else {
                val files = directory.read()
                val plan = withContext(dispatcher) { library.preview(files) }
                if (plan.changes.isEmpty()) status = TransferStatus.Unchanged else preview = plan
            }
        }
    }

    fun discard() { preview = null }

    suspend fun confirm() {
        val plan = preview ?: return
        discard()
        busy = true
        perform {
            currentCoroutineContext().ensureActive()
            // Once the disk commit starts, finish refreshing even if navigation closes the screen.
            withContext(NonCancellable) {
                withContext(dispatcher) { plan.apply() }
                status = TransferStatus.RefreshFailed
                reload()
                status = TransferStatus.Applied
            }
        }
    }

    private suspend fun perform(action: suspend () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ConfigError) {
            invalid = e
            status = TransferStatus.Failed
        } catch (_: ConfigPreviewStaleException) {
            if (status != TransferStatus.RefreshFailed) status = TransferStatus.Stale
        } catch (_: Exception) {
            if (status != TransferStatus.RefreshFailed) status = TransferStatus.Failed
        } finally {
            busy = false
        }
    }
}
