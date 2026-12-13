package app.skerry.ui.host

import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.ssh.SshConfigParser
import app.skerry.shared.sync.DeviceLocalRecords
import app.skerry.shared.vault.Credential
import app.skerry.shared.vault.CredentialSecret
import app.skerry.shared.vault.CredentialStore
import app.skerry.shared.vault.FileCredentialUsageLog
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.WorkspaceLayoutStore
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.identity.CredentialManagerController
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SshImportPersistenceTest {
    @Test
    fun `SSH import persists credentials profiles and order in one snapshot`() = runTest {
        fixture { f ->
            f.hosts.persistSshConfig(entries, aliases, "root")
            assertEquals(1, f.replacements, "one atomic snapshot must include identities, hosts and layout")
            f.reopen()
            val stored = f.store.all().associateBy { it.label }
            assertEquals(3, stored.size)
            assertEquals(2, CredentialStore(f.vault).all().size)
            assertEquals(stored.getValue("bastion").id, stored.getValue("web").jumpHostId)
            assertEquals(stored.getValue("bastion").credentialId, stored.getValue("shared").credentialId)
        }
    }

    @Test
    fun `failed save leaves no credentials profiles order or usage after reopening`() = runTest {
        fixture { f ->
            val usage = FileCredentialUsageLog(f.dir.resolve("usage").toString().toPath(), FileSystem.SYSTEM) { "2026-12-13T12:00:00Z" }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val credentials = CredentialManagerController(CredentialStore(f.vault), usage, this) { "unused" }
            val edit = SshConfigImportEdit(f.hosts, credentials, f.vault, dispatcher, dispatcher)
            val before = f.vault.records()
            f.failSave = true
            assertFalse(edit.submit(entries, aliases, "root"))
            assertTrue(edit.failed)
            assertFalse(edit.busy)
            advanceUntilIdle()
            assertEquals(emptyList(), usage.all())
            assertEquals(before, f.vault.records())
            f.reopen()
            assertEquals(emptyList(), f.store.all())
            assertEquals(emptyList(), CredentialStore(f.vault).all())
            assertEquals(before, f.vault.records())
            f.failSave = false
            assertTrue(edit.submit(entries, aliases, "root"))
            advanceUntilIdle()
            assertEquals(2, usage.all().size)
            assertEquals(3, f.hosts.hosts.size)
            assertEquals(2, credentials.credentials.size)
            assertEquals(f.hosts.hosts.map { it.id }, WorkspaceLayoutStore(f.vault).read().hostOrder)
            val filter = DeviceLocalRecords(f.vault)
            val credentialIds = credentials.credentials.map { it.id }.toSet()
            f.vault.records().filter { it.id in credentialIds }.forEach { assertTrue(filter.blocksOutgoing(it)) }
        }
    }

    @Test
    fun `queued import yields to UI and rejects repeats cancellation and a changed vault session`() = runTest {
        fixture { f ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val edit = SshConfigImportEdit(f.hosts, null, f.vault, dispatcher, dispatcher)
            val pending = launch(start = CoroutineStart.UNDISPATCHED) { edit.submit(entries, aliases, "root") }
            assertTrue(edit.busy)
            assertEquals(0, f.replacements)
            assertFalse(edit.submit(entries, aliases, "root"))
            pending.cancel()
            pending.join()
            assertFalse(edit.busy)
            assertFalse(edit.failed)
            assertEquals(0, f.replacements)
            val stale = launch(start = CoroutineStart.UNDISPATCHED) { assertFalse(edit.submit(entries, aliases, "root")) }
            f.reopen()
            stale.join()
            assertEquals(0, f.replacements)
            assertTrue(edit.submit(entries, aliases, "root"))
            assertEquals(1, f.replacements)
        }
    }

    @Test
    fun `catalog failure after commit can retry without duplicating the import`() = runTest {
        fixture { f ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val edit = SshConfigImportEdit(f.hosts, null, f.vault, dispatcher, dispatcher)
            f.afterMove = { f.failRead = true }
            assertFalse(edit.submit(entries, aliases, "root"))
            assertTrue(edit.failed)
            assertFalse(edit.canChangeSelection)
            assertEquals(1, f.replacements)
            assertEquals(emptyList(), f.hosts.hosts)
            f.failRead = false
            assertTrue(edit.submit(entries, aliases, "root"))
            assertEquals(1, f.replacements)
            assertEquals(3, f.hosts.hosts.size)
            assertEquals(2, CredentialStore(f.vault).all().size)
        }
    }

    @Test
    fun `cancellation after replacement still refreshes both catalogs and retry creates no records`() = runTest {
        fixture { f ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val credentials = CredentialManagerController(CredentialStore(f.vault)) { "unused" }
            val edit = SshConfigImportEdit(f.hosts, credentials, f.vault, dispatcher, dispatcher)
            lateinit var job: Job
            f.afterMove = { job.cancel() }
            job = launch { edit.submit(entries, aliases, "root") }
            job.join()
            assertTrue(job.isCancelled)
            assertFalse(edit.busy)
            assertEquals(3, f.hosts.hosts.size)
            assertEquals(2, credentials.credentials.size)
            assertTrue(edit.submit(entries, aliases, "root"))
            assertEquals(1, f.replacements)
        }
    }

    @Test
    fun `planning uses stored labels even when the credential catalog is stale`() = runTest {
        fixture { f ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val credentials = CredentialManagerController(CredentialStore(f.vault)) { "unused" }
            CredentialStore(f.vault).put(Credential("existing", "first", CredentialSecret.Password("synthetic")))
            assertEquals(emptyList(), credentials.credentials)
            val edit = SshConfigImportEdit(f.hosts, credentials, f.vault, dispatcher, dispatcher)
            assertTrue(edit.submit(entries, aliases, "root"))
            assertEquals(setOf("first", "first (2)", "second"), credentials.credentials.map { it.label }.toSet())
        }
    }

    private val entries = SshConfigParser.parse("""
        Host bastion
          HostName bastion.example
          IdentityFile ~/.ssh/first
        Host web
          HostName web.example
          IdentityFile ~/.ssh/second
          ProxyJump bastion
        Host shared
          HostName shared.example
          IdentityFile ~/.ssh/first
    """.trimIndent()).hosts
    private val aliases = entries.map { it.alias }.toSet()

    private suspend fun fixture(block: suspend (ImportFixture) -> Unit) {
        initializeVaultCrypto()
        val f = ImportFixture()
        try { block(f) } finally {
            f.vault.lock()
            f.dir.toFile().deleteRecursively()
        }
    }

    private class ImportFixture {
        val dir = Files.createTempDirectory("skerry-ssh-import")
        var failSave = false
        var failRead = false
        var replacements = 0
        var afterMove: () -> Unit = {}
        private val fs = object : ForwardingFileSystem(FileSystem.SYSTEM) {
            override fun atomicMove(source: Path, target: Path) {
                replacements++
                if (failSave) throw java.io.IOException("synthetic save failure")
                super.atomicMove(source, target)
                afterMove()
            }
        }
        private val crypto = IonspinVaultCrypto()
        private val file = FileVault(dir.resolve("vault").toString().toPath(), crypto, "device", fs) { "2026-12-13T12:00:00Z" }
        val vault = object : Vault by file {
            override fun openPayload(id: String): ByteArray? {
                check(!failRead) { "synthetic reload failure" }
                return file.openPayload(id)
            }
        }
        val store = VaultHostStore(vault)
        private var next = 0
        val hosts: HostManagerController
        init {
            file.createWithDataKey(crypto.newDataKey())
            hosts = HostManagerController(store) { "import-${next++}" }
            replacements = 0
        }
        fun reopen() {
            val key = checkNotNull(vault.exportDataKey())
            vault.lock()
            assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        }
    }

}
