package app.skerry.shared.vault

import app.skerry.shared.runbook.Runbook
import app.skerry.shared.runbook.VaultRunbookStore
import app.skerry.shared.snippet.Snippet
import app.skerry.shared.snippet.VaultSnippetStore
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem

class LibraryFolderPersistenceTest {
    private val crypto = IonspinVaultCrypto()
    private var saves = 0
    private var fail = false
    private val fs = object : ForwardingFileSystem(FakeFileSystem()) {
        override fun atomicMove(source: Path, target: Path) {
            saves++
            if (fail) throw IOException("simulated failure")
            super.atomicMove(source, target)
        }
    }

    private fun create(name: String, key: DataKey = crypto.newDataKey()) =
        FileVault("/$name".toPath(), crypto, name, fs) { "2026-01-01T00:00:00Z" }.apply { createWithDataKey(key) }

    private fun reopen(vault: Vault) {
        val key = checkNotNull(vault.exportDataKey())
        vault.lock()
        assertEquals(UnlockResult.Success, vault.unlockWithDataKey(key))
    }

    @Test
    fun eachLibraryMovesContentAndOrderInOneReplacement() = runBlocking {
        initializeVaultCrypto()
        val vault = create("local")
        val snippets = VaultSnippetStore(vault)
        val runbooks = VaultRunbookStore(vault)
        repeat(3) { i ->
            snippets.put(Snippet("s$i", "s$i", "date", group = "old"))
            runbooks.put(Runbook("r$i", "r$i", group = "old"))
        }
        val order = LibraryOrderStore(vault)
        order.write(LibraryOrder(listOf("s0", "s1", "s2"), listOf("r0", "r1", "r2")))
        fun moveSnippets() = snippets.reorder { rows ->
            rows.reversed().map { if (it.id == "s2") it else it.copy(group = "new") }
        }
        fun moveRunbooks() = runbooks.reorder { rows ->
            rows.reversed().map { if (it.id == "r2") it else it.copy(group = "new") }
        }

        for (move in listOf(::moveSnippets, ::moveRunbooks)) {
            val before = vault.records()
            val oldSnippets = snippets.all()
            val oldRunbooks = runbooks.all()
            val oldOrder = order.read()
            fail = true
            saves = 0
            assertFailsWith<IOException> { move() }
            assertEquals(1, saves)
            assertEquals(before, vault.records())
            reopen(vault)
            assertEquals(oldOrder, order.read())
            assertEquals(oldSnippets, snippets.all())
            assertEquals(oldRunbooks, runbooks.all())
            fail = false
            saves = 0
            move()
            assertEquals(1, saves)
            reopen(vault)
        }
        assertEquals(listOf("s2", "s1", "s0"), snippets.all().map { it.id })
        assertEquals(listOf("r2", "r1", "r0"), runbooks.all().map { it.id })
        assertEquals(listOf("old", "new", "new"), snippets.all().map { it.group })
        assertEquals(listOf("old", "new", "new"), runbooks.all().map { it.group })
        assertEquals(listOf(1L, 1L), vault.records().filter { it.id in setOf("s2", "r2") }.map { it.version })
        vault.lock()
        assertTrue(snippets.all().isEmpty())
        assertTrue(runbooks.all().isEmpty())
    }

    @Test
    fun mergeWaitingForFolderEditObservesCompleteBatch() = runBlocking {
        initializeVaultCrypto()
        val vault = create("local")
        val remote = create("peer", checkNotNull(vault.exportDataKey()))
        val snippets = VaultSnippetStore(vault)
        val runbooks = VaultRunbookStore(vault)
        repeat(2) { i ->
            snippets.put(Snippet("s$i", "s$i", "date"))
            runbooks.put(Runbook("r$i", "r$i"))
        }
        VaultSnippetStore(remote).put(Snippet("peer-s", "remote", "date"))
        VaultRunbookStore(remote).put(Runbook("peer-r", "remote"))
        val records = remote.records()
        remote.lock()
        val started = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val merge = async(Dispatchers.IO) {
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            started.countDown()
            vault.mergeRemote(records)
        }
        snippets.reorder { rows ->
            ready.countDown()
            assertTrue(started.await(10, TimeUnit.SECONDS))
            rows.map { if (it.group == null && it.label != "remote") it.copy(group = "new") else it }
        }
        runbooks.reorder { rows -> rows.map { if (it.group == null && it.label != "remote") it.copy(group = "new") else it } }
        merge.await()
        reopen(vault)
        assertEquals(listOf("new", "new", null), snippets.all().map { it.group })
        assertEquals(listOf("new", "new", null), runbooks.all().map { it.group })
        vault.lock()
    }
}
