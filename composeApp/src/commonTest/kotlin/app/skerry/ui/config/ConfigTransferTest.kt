package app.skerry.ui.config

import app.skerry.shared.config.ConfigLibrary
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultWrite
import app.skerry.ui.identity.FakeCredVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConfigTransferTest {
    @Test
    fun vaultChangeDuringReviewRequiresFreshImportWithoutReloading() = runTest {
        val vault = FakeCredVault()
        val library = ConfigLibrary(vault)
        val snapshot = library.export().toMutableMap()
        snapshot["layout.toml"] = snapshot.getValue("layout.toml").replace("groups = []", "groups = [\"Empty\"]")
        var refresh = 0
        val transfer = ConfigTransfer(library, StandardTestDispatcher(testScheduler)) { refresh++ }
        val directory = object : ConfigDirectory {
            override suspend fun read() = snapshot
            override suspend fun write(files: Map<String, String>) = error("unexpected")
        }
        assertTrue(transfer.start(export = false))
        transfer.selected(directory)
        vault.put("credential", RecordType.CREDENTIAL, byteArrayOf())
        val changed = vault.records()

        transfer.confirm()

        assertEquals("Stale", transfer.status.name)
        assertEquals(changed, vault.records())
        assertEquals(0, refresh)
        assertNull(transfer.preview)
        assertNull(transfer.invalid)
        assertFalse(transfer.busy)
        assertTrue(transfer.start(export = false))
        transfer.selected(directory)
        assertEquals(1, transfer.preview?.changes?.size)
    }

    @Test
    fun unrelatedApplyFailureKeepsGenericFailureStatus() = runTest {
        val vault = object : Vault by FakeCredVault() {
            override fun putAll(writes: List<VaultWrite>) { error("unrelated failure") }
        }
        val library = ConfigLibrary(vault)
        val snapshot = library.export().toMutableMap()
        snapshot["layout.toml"] = snapshot.getValue("layout.toml").replace("groups = []", "groups = [\"Empty\"]")
        var refresh = 0
        val transfer = ConfigTransfer(library, StandardTestDispatcher(testScheduler)) { refresh++ }
        val directory = object : ConfigDirectory {
            override suspend fun read() = snapshot
            override suspend fun write(files: Map<String, String>) = error("unexpected")
        }
        transfer.start(export = false)
        transfer.selected(directory)

        transfer.confirm()

        assertEquals(TransferStatus.Failed, transfer.status)
        assertEquals(0, refresh)
        assertNull(transfer.preview)
        assertFalse(transfer.busy)
    }

    @Test
    fun cancellationReleasesBusyAndRejectsSecondPicker() = runTest {
        val files = ConfigLibrary(FakeCredVault())
        val transfer = ConfigTransfer(files, StandardTestDispatcher(testScheduler)) {}
        val directory = object : ConfigDirectory {
            override suspend fun read(): Map<String, String> = CompletableDeferred<Map<String, String>>().await()
            override suspend fun write(files: Map<String, String>) = error("unexpected")
        }
        assertTrue(transfer.start(export = false))
        val job = launch { transfer.selected(directory) }
        runCurrent()
        assertTrue(transfer.busy)
        assertFalse(transfer.start(export = true))
        job.cancelAndJoin()
        assertFalse(transfer.busy)
        assertTrue(transfer.start(export = false))
        transfer.selected(null)
        assertFalse(transfer.busy)
    }

    @Test
    fun previewIsReadOnlyAndConfirmationDoesNotReopenDirectory() = runTest {
        val vault = FakeCredVault()
        val files = ConfigLibrary(vault)
        val snapshot = files.export().toMutableMap()
        snapshot["layout.toml"] = snapshot.getValue("layout.toml").replace("groups = []", "groups = [\"Empty\"]")
        var refresh = 0
        val transfer = ConfigTransfer(files, StandardTestDispatcher(testScheduler)) { refresh++ }
        val directory = object : ConfigDirectory {
            override suspend fun read() = snapshot
            override suspend fun write(files: Map<String, String>) = error("unexpected")
        }
        transfer.start(export = false)
        transfer.selected(directory)
        assertTrue(vault.records().isEmpty())
        assertEquals(1, transfer.preview?.changes?.size)
        snapshot.clear()
        transfer.confirm()
        transfer.confirm()
        assertEquals(1, refresh)
        assertEquals(1, vault.records().size)
    }
}
