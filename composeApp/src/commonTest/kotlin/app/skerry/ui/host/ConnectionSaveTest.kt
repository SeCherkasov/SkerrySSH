package app.skerry.ui.host

import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.vault.CredentialSecret
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultWrite
import app.skerry.ui.identity.CredentialManagerController
import app.skerry.ui.identity.FakeCredVault
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionSaveTest {
    private val backing = FakeCredVault()
    private val vault = object : Vault by backing {
        override var revision = 1L
        override var isUnlocked = true
        override fun lock() { isUnlocked = false; revision++ }
        var failWrite = false
        val batches = mutableListOf<List<RecordType>>()
        var afterWrite: () -> Unit = {}
        var afterRead: (String) -> Unit = {}

        override fun putAll(writes: List<VaultWrite>) {
            check(!failWrite)
            batches += writes.map { it.type }
            writes.forEach { backing.put(it.id, it.type, it.payload.copyOf()) }
            revision++
            afterWrite()
        }

        override fun openPayload(id: String): ByteArray? = backing.openPayload(id).also { afterRead(id) }
    }
    private val store = VaultHostStore(vault)
    private val hosts = HostManagerController(store) { "host" }
    private val credentials = CredentialManagerController(CredentialStore(vault)) { "secret" }
    private val form = NewConnectionFormState().apply {
        name = "web"
        address = "example.org"
        username = "user"
        authMode = AuthMode.NEW_PASSWORD
        password = "synthetic"
    }

    private fun TestScope.newSave() = StandardTestDispatcher(testScheduler).let {
        ConnectionSave(hosts, credentials, vault, it, it)
    }

    @Test
    fun `one click snapshots fields and writes secret profile and order once off the caller`() = runTest {
        val save = newSave()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { assertEquals("host", save.submit(form)) }
        assertTrue(save.busy)
        assertFalse(save.editable)
        assertTrue(vault.records().isEmpty())
        form.name = "later"
        form.password = "later"
        assertNull(save.submit(form))
        pending.join()
        assertFalse(save.busy)
        assertEquals(listOf(RecordType.CREDENTIAL, RecordType.HOST, RecordType.GROUP), vault.batches.single())
        val host = hosts.hosts.single()
        assertEquals("web", host.label)
        assertEquals("secret", host.credentialId)
        assertEquals(CredentialSecret.Password("synthetic"), credentials.find(host.credentialId)?.secret)
        assertFalse(save.editable)
        assertEquals("", form.password)
        assertNull(save.submit(form))
        val edit = NewConnectionFormState.fromHost(host).apply { name = "edited" }
        assertEquals(host.id, newSave().submit(edit, host.id))
        assertEquals(listOf(RecordType.HOST), vault.batches.last())
        assertEquals("edited", hosts.hosts.single().label)
        assertEquals("secret", hosts.hosts.single().credentialId)
    }

    @Test
    fun `failed write leaves no orphan or publication and can be retried`() = runTest {
        val save = newSave()
        vault.failWrite = true
        assertNull(save.submit(form))
        assertTrue(save.failed)
        assertFalse(save.busy)
        assertTrue(save.editable)
        assertEquals("synthetic", form.password)
        assertTrue(vault.records().isEmpty())
        assertTrue(credentials.credentials.isEmpty())
        assertTrue(hosts.hosts.isEmpty())
        vault.failWrite = false
        assertEquals("host", save.submit(form))
        assertFalse(save.failed)
    }

    @Test
    fun `queued cancellation and lock unlock both abort before writing`() = runTest {
        val save = newSave()
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { save.submit(form) }
        cancelled.cancel()
        cancelled.join()
        assertFalse(save.busy)
        assertFalse(save.failed)
        val stale = launch(start = CoroutineStart.UNDISPATCHED) { assertNull(save.submit(form)) }
        vault.lock()
        vault.isUnlocked = true
        stale.join()
        assertTrue(save.failed)
        assertTrue(vault.records().isEmpty())
    }

    @Test
    fun `cancellation after commit refreshes both catalogs without reporting success`() = runTest {
        val save = newSave()
        lateinit var job: Job
        vault.afterWrite = { job.cancel() }
        job = launch {
            save.submit(form)
            error("cancelled save returned normally")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(save.busy)
        assertFalse(save.failed)
        assertEquals(credentials.credentials.single().id, hosts.hosts.single().credentialId)
        assertEquals(1, vault.batches.size)
    }

    @Test
    fun `lock during reload drops both catalogs and retry only refreshes`() = runTest {
        val save = newSave()
        vault.afterRead = { if (it == "secret") vault.lock() }
        assertNull(save.submit(form))
        assertTrue(save.failed)
        assertTrue(save.committed)
        assertFalse(save.editable)
        assertTrue(credentials.credentials.isEmpty())
        assertTrue(hosts.hosts.isEmpty())
        vault.afterRead = {}
        vault.isUnlocked = true
        assertEquals("host", save.submit(form))
        assertEquals(1, vault.batches.size)
        assertEquals("secret", hosts.hosts.single().credentialId)
    }

    @Test
    fun `sync during reload supersedes the prepared profile`() = runTest {
        vault.afterRead = {
            if (it == "secret") {
                vault.afterRead = {}
                store.put(store.all().single().copy(label = "peer"))
            }
        }
        assertEquals("host", newSave().submit(form))
        assertEquals("peer", hosts.hosts.single().label)
    }

    @Test
    fun `manual stores still accept a new key and missing keychain fails closed`() = runTest {
        val manual = hostCatalogOf()
        form.authMode = AuthMode.NEW_KEY
        form.privateKeyPem = "synthetic key"
        assertNull(ConnectionSave(manual, null, null).submit(form))
        assertTrue(manual.hosts.isEmpty())
        assertEquals("gen-0", ConnectionSave(manual, credentials, null).submit(form))
        assertEquals("secret", manual.hosts.single().credentialId)
        assertEquals(CredentialSecret.PrivateKey("synthetic key", null), credentials.credentials.single().secret)
        assertEquals("", form.privateKeyPem)
    }
}
