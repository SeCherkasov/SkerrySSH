package app.skerry.ui.host

import app.skerry.shared.host.Host
import app.skerry.shared.host.VaultHostStore
import app.skerry.shared.vault.FileVault
import app.skerry.shared.vault.IonspinVaultCrypto
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.WorkspaceLayoutStore
import app.skerry.shared.vault.initializeVaultCrypto
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostGroupPersistenceTest {
    private val dir = Files.createTempDirectory("skerry-host-groups")

    @AfterTest
    fun cleanUp() { dir.toFile().deleteRecursively() }

    @Test
    fun `a failed rename or ungroup keeps all ten hosts and both folder lists on disk and screen`() = runTest {
        initializeVaultCrypto()
        val crypto = IonspinVaultCrypto()
        var fail = false
        var replacements = 0
        val fs = object : ForwardingFileSystem(FileSystem.SYSTEM) {
            override fun atomicMove(source: Path, target: Path) {
                replacements++
                if (fail) throw java.io.IOException("simulated write failure")
                super.atomicMove(source, target)
            }
        }
        val vault = FileVault(dir.resolve("vault").toString().toPath(), crypto, "device", fs) { "2026-12-12T12:00:00Z" }
        vault.createWithDataKey(crypto.newDataKey())
        val store = VaultHostStore(vault)
        val layout = WorkspaceLayoutStore(vault)
        val original = List(10) { Host("h$it", "host$it", "example.com", 22, "root", "Prod") }
        store.putAll(original)
        layout.updateGroups(listOf("Prod", "Other"), listOf("Prod"))
        val hosts = HostManagerController(store) { error("unexpected new host") }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val edit = HostGroupEdit(hosts, vault, worker = dispatcher, ui = dispatcher)
        fun reopen() {
            val key = checkNotNull(vault.exportDataKey())
            vault.lock()
            assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
        }

        for (next in listOf("Ops", null)) {
            val old = checkNotNull(hosts.hosts.first().group)
            val before = layout.read()
            val records = vault.records()
            fail = true
            replacements = 0
            assertFalse(edit.submit(old, next))
            assertTrue(edit.failed)
            assertFalse(edit.busy)
            assertEquals(1, replacements)
            assertEquals(records, vault.records())
            reopen()
            assertEquals(before, layout.read())
            assertEquals(original.map { it.copy(group = old) }, hosts.hosts)
            assertEquals(hosts.hosts, store.all())

            fail = false
            replacements = 0
            assertTrue(edit.submit(old, next))
            assertFalse(edit.failed)
            assertEquals(1, replacements)
            reopen()
            assertEquals(original.map { it.copy(group = next) }, hosts.hosts)
            assertEquals(hosts.hosts, store.all())
            assertEquals(listOfNotNull(next, "Other"), layout.read().groups)
            assertEquals(listOfNotNull(next), layout.read().remoteDesktopGroups)
        }
    }
}
