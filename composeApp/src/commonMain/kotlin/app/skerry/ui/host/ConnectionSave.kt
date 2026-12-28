package app.skerry.ui.host

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.skerry.shared.host.Host
import app.skerry.shared.vault.Credential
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

/** One form owns one save. After a successful write only the catalog refresh may be retried. */
internal class ConnectionSave(
    private val hosts: HostManagerController,
    private val credentials: CredentialManagerController?,
    private val vault: Vault?,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    ui: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val reload = vault?.let {
        VaultCatalogReloader(it, buildList {
            add(VaultCatalogReload(setOf(RecordType.HOST, RecordType.GROUP), hosts::prepareReload))
            credentials?.let { add(VaultCatalogReload(setOf(RecordType.CREDENTIAL), it::prepareReload)) }
        }, worker, ui)
    }

    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    private var savedId by mutableStateOf<String?>(null)
    val committed: Boolean get() = savedId != null
    val editable: Boolean get() = !busy && !committed
    private var addedSecret = false
    private var finished = false

    fun canSubmit(form: NewConnectionFormState): Boolean = !busy && !finished && (committed || form.canSave)

    suspend fun submit(form: NewConnectionFormState, editId: String? = null): String? {
        if (!canSubmit(form)) return null
        busy = true
        failed = false
        val owner = currentCoroutineContext()
        try {
            owner.ensureActive()
            // Cancellation can abort until putAll. After replacement the controllers outlive the
            // screen and must still see the new catalogs, even if the form has been disposed.
            val published = withContext(NonCancellable) {
                if (!committed) commit(form, editId, owner)
                refresh()
            }
            owner.ensureActive()
            failed = !published
            finished = published
            return savedId.takeIf { published }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            owner.ensureActive()
            failed = true
            return null
        } finally {
            busy = false
        }
    }

    private suspend fun commit(form: NewConnectionFormState, editId: String?, owner: CoroutineContext) {
        val revision = vault?.revision
        var secret: Credential? = null
        val credentialId = form.resolveCredentialId { draft ->
            checkNotNull(credentials).newCredential(draft).also { secret = it }.id
        }
        val host = hosts.prepareHost(form.toDraft(editId, credentialId))
        persist(host, secret, revision, owner)
        savedId = host.id
        form.password = ""
        form.privateKeyPem = ""
        form.passphrase = ""
        secret?.let {
            addedSecret = true
            credentials?.recordImported(listOf(it))
        }
    }

    private suspend fun persist(host: Host, secret: Credential?, revision: Long?, owner: CoroutineContext) {
        fun write() = hosts.persistConnection(host, secret, { checkNotNull(credentials).putPreview(it) }) {
            owner.ensureActive()
        }
        // Only the in-memory design catalog has no vault.
        if (vault == null) return write()
        withContext(worker) {
            vault.transaction {
                owner.ensureActive()
                check(vault.isUnlocked && vault.revision == revision)
                write()
            }
        }
    }

    private suspend fun refresh(): Boolean {
        if (reload != null) {
            return if (addedSecret) reload.reload() else reload.reload(setOf(RecordType.HOST))
        }
        hosts.reload()
        if (addedSecret) credentials?.reload()
        return true
    }
}
