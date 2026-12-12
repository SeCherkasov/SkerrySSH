package app.skerry.ui.host

import app.skerry.shared.host.Host
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.ui.vault.FakeVault
import app.skerry.ui.vault.VaultCatalogReload
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostGroupEditTest {
    private val original = Host("a", "web", "example.com", 22, "root", "Prod")
    private val store = FakeHostStore(original)
    private val hosts = HostManagerController(store) { error("unexpected new host") }
    private val vault = object : Vault by FakeVault(exists = true) {
        override var revision = 1L
        override var isUnlocked = true
        override fun lock() { isUnlocked = false; revision++ }
    }

    @Test
    fun `a merge during reload replaces the prepared hosts and folders together`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val publications = mutableListOf<Long>()
        val folders = VaultCatalogReload(setOf(RecordType.GROUP)) {
            val revision = vault.revision
            if (revision == 1L) {
                store.put(original.copy(label = "peer", group = "Newer"))
                vault.revision++
            }
            val publish: () -> Unit = { publications += revision }
            publish
        }
        val edit = HostGroupEdit(hosts, vault, folders, dispatcher, dispatcher)
        assertTrue(edit.submit("Prod", "Ops"))
        assertEquals(listOf(2L), publications)
        assertEquals("peer", hosts.hosts.single().label)
        assertEquals("Newer", hosts.hosts.single().group)
    }

    @Test
    fun `a lock while preparing folders discards both projections`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val folders = VaultCatalogReload(setOf(RecordType.GROUP)) {
            vault.lock()
            val publish: () -> Unit = { error("published after lock") }
            publish
        }
        val edit = HostGroupEdit(hosts, vault, folders, dispatcher, dispatcher)
        assertFalse(edit.submit("Prod", "Ops"))
        assertEquals(listOf(original), hosts.hosts)
        assertFalse(edit.busy)
    }

    @Test
    fun `closing the dialog after commit refreshes hosts without publishing to the closed screen`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        lateinit var job: Job
        lateinit var edit: HostGroupEdit
        val folders = VaultCatalogReload(setOf(RecordType.GROUP)) {
            edit.close()
            job.cancel()
            val publish: () -> Unit = { error("updated a closed screen") }
            publish
        }
        edit = HostGroupEdit(hosts, vault, folders, dispatcher, dispatcher)
        job = launch {
            edit.submit("Prod", "Ops")
            error("cancelled edit returned normally")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(edit.busy)
        assertEquals("Ops", hosts.hosts.single().group)
        assertEquals(hosts.hosts, store.all())
    }

    @Test
    fun `a queued edit cannot cross a lock and unlock`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val edit = HostGroupEdit(hosts, vault, worker = dispatcher, ui = dispatcher)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { assertFalse(edit.submit("Prod", "Ops")) }
        vault.lock()
        vault.isUnlocked = true
        pending.join()
        assertEquals(listOf(original), store.all())
        assertFalse(edit.busy)
    }

    @Test
    fun `queued cancellation and duplicate submission do not write and a retry succeeds`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val edit = HostGroupEdit(hosts, vault, worker = dispatcher, ui = dispatcher)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { edit.submit("Prod", "Ops") }
        assertTrue(edit.busy)
        assertFalse(edit.submit("Prod", null))
        pending.cancel()
        pending.join()
        assertFalse(edit.busy)
        assertFalse(edit.failed)
        assertEquals(listOf(original), store.all())
        assertTrue(edit.submit("Prod", "Ops"))
        assertEquals("Ops", hosts.hosts.single().group)
    }
}
