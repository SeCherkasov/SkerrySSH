package app.skerry.ui.host

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.ui.vault.VaultCatalogReload
import app.skerry.ui.vault.VaultCatalogReloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One edit dialog owns one submission. Only the in-memory previews have no vault. */
internal class HostGroupEdit(
    private val hosts: HostManagerController?,
    private val vault: Vault?,
    folders: VaultCatalogReload? = null,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    ui: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val reload = if (vault != null && hosts != null) {
        val profiles = VaultCatalogReload(setOf(RecordType.HOST, RecordType.GROUP), hosts::prepareReload)
        VaultCatalogReloader(vault, listOf(profiles), worker, ui)
    } else null

    private val unregister = folders?.let { reload?.register(listOf(it)) }

    // Only the folder projection belongs to the screen. The host catalog outlives it.
    fun close() { unregister?.invoke() }

    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    suspend fun submit(oldName: String, newName: String?): Boolean {
        if (busy) return false
        busy = true
        failed = false
        val owner = currentCoroutineContext()
        try {
            owner.ensureActive()
            if (vault == null) {
                hosts?.renameGroup(oldName, newName) { owner.ensureActive() }
                hosts?.reload()
                return true
            }
            val revision = vault.revision
            // Cancellation can stop a queued edit. Once the file replacement starts, finish
            // refreshing from the current revision even if the submitting coroutine is cancelled.
            val published = withContext(NonCancellable) {
                withContext(worker) {
                    vault.transaction {
                        owner.ensureActive()
                        check(vault.isUnlocked && vault.revision == revision)
                        checkNotNull(hosts).renameGroup(oldName, newName) { owner.ensureActive() }
                    }
                }
                checkNotNull(reload).reload()
            }
            owner.ensureActive()
            return published
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            owner.ensureActive()
            failed = true
            return false
        } finally {
            busy = false
        }
    }
}
