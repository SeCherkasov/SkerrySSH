package app.skerry.ui.config

import app.skerry.shared.config.ConfigLibrary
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
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConfigTransferTest {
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
