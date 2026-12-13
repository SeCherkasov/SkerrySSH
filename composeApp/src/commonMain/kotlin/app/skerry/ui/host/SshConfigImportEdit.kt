package app.skerry.ui.host

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.skerry.shared.ssh.SshConfigHost
import app.skerry.shared.ssh.SshConfigImportPlan
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.ui.identity.CredentialManagerController
import app.skerry.ui.vault.VaultCatalogReload
import app.skerry.ui.vault.VaultCatalogReloader
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One dialog owns a batch. A retry after commit only refreshes catalogs; it never creates new IDs. */
internal class SshConfigImportEdit(
    private val hosts: HostManagerController?,
    private val credentials: CredentialManagerController?,
    private val vault: Vault?,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    ui: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val reload = vault?.let {
        VaultCatalogReloader(it, buildList {
            hosts?.let { add(VaultCatalogReload(setOf(RecordType.HOST, RecordType.GROUP), it::prepareReload)) }
            credentials?.let { add(VaultCatalogReload(setOf(RecordType.CREDENTIAL), it::prepareReload)) }
        }, worker, ui)
    }
    private var committed = false

    val canChangeSelection: Boolean get() = !busy && !committed

    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    suspend fun submit(parsed: List<SshConfigHost>, selected: Set<String>, defaultUser: String?): Boolean {
        if (busy) return false
        busy = true
        failed = false
        val owner = currentCoroutineContext()
        try {
            owner.ensureActive()
            if (vault == null) return preview(owner, parsed, selected, defaultUser)
            // Once the snapshot is replaced, complete the catalog refresh even if the submitting
            // screen goes away. The original owner can still cancel work up to the commit.
            val published = withContext(NonCancellable) {
                if (!committed) {
                    val plan = persist(vault, owner, parsed, selected, defaultUser)
                    committed = true
                    credentials?.recordImported(plan.credentials)
                }
                checkNotNull(reload).reload()
            }
            owner.ensureActive()
            if (!published) failed = true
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

    /** Design previews use in-memory stores and have no vault session to refresh. */
    private fun preview(
        owner: CoroutineContext,
        parsed: List<SshConfigHost>,
        selected: Set<String>,
        defaultUser: String?,
    ): Boolean {
        if (!committed) {
            val plan = hosts?.persistSshConfig(parsed, selected, defaultUser) { owner.ensureActive() }
            committed = true
            plan?.let { credentials?.importCredentials(it.credentials) }
        }
        hosts?.reload()
        return true
    }

    private suspend fun persist(
        target: Vault,
        owner: CoroutineContext,
        parsed: List<SshConfigHost>,
        selected: Set<String>,
        defaultUser: String?,
    ): SshConfigImportPlan {
        val revision = target.revision
        return withContext(worker) {
            target.transaction {
                owner.ensureActive()
                check(target.isUnlocked && target.revision == revision)
                checkNotNull(hosts).persistSshConfig(parsed, selected, defaultUser) { owner.ensureActive() }
            }
        }
    }
}
