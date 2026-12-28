package app.skerry.android

import app.skerry.shared.ssh.DynamicForwardSpec
import app.skerry.shared.ssh.LocalForwardSpec
import app.skerry.shared.ssh.PtySize
import app.skerry.shared.ssh.RemoteForwardSpec
import app.skerry.shared.ssh.ShellChannel
import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshConnection
import app.skerry.shared.ssh.SshTarget
import app.skerry.shared.ssh.SshTransport
import app.skerry.shared.terminal.VaultTerminalHistoryStore
import app.skerry.shared.terminal.TerminalHistoryEdit.Record
import app.skerry.shared.terminal.terminalHistoryKey
import app.skerry.shared.vault.DataKey
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.UnlockResult
import app.skerry.shared.vault.Vault
import app.skerry.shared.vault.VaultRecord
import app.skerry.shared.vault.VaultWrite
import app.skerry.ui.connection.ConnectionUiState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AndroidVaultHandoffTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun historyResumesAfterHandoffWithoutReplayingQueuedCommands() = runTest {
        val disk = SnapshotFile()
        val handoff = AndroidVaultHandoff()
        val old = handoff.replace { SnapshotVault(disk) }
        old.unlock(charArrayOf())
        val connection = PendingShellConnection()
        val transport = object : SshTransport {
            override suspend fun connect(target: SshTarget, auth: SshAuth): SshConnection = connection
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val previousDeps = KeepAliveRuntime.deps
        try {
            KeepAliveRuntime.deps = KeepAliveRuntime.GraphDeps(transport, null, null, old, null)
            val writer = checkNotNull(KeepAliveRuntime.liveHistory.openSession("host", "host"))
            writer.prepare(Record("persisted"))?.invoke()
            val queued = checkNotNull(writer.prepare(Record("stale")))
            val fresh = handoff.replace { SnapshotVault(disk) }
            fresh.unlock(charArrayOf())
            KeepAliveRuntime.deps = KeepAliveRuntime.GraphDeps(transport, null, null, fresh, null)
            assertFalse(queued())
            writer.prepare(Record("after handoff"))?.invoke()
            assertEquals(listOf("after handoff", "persisted"), VaultTerminalHistoryStore(fresh).load("host"))
        } finally {
            KeepAliveRuntime.deps = previousDeps
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun processOwnedShellOpenedDuringHandoffPreservesSavedHistory() = runTest {
        val disk = SnapshotFile()
        val handoff = AndroidVaultHandoff()
        val old = handoff.replace { SnapshotVault(disk) }
        old.unlock(charArrayOf())
        val target = SshTarget("host", username = "user")
        val key = terminalHistoryKey(target.connectionType.name, target.username, target.host, target.port)
        val saved = listOf("echo earlier", "pwd")
        VaultTerminalHistoryStore(old).save(key, saved)
        val connection = PendingShellConnection()
        val transport = object : SshTransport {
            override suspend fun connect(target: SshTarget, auth: SshAuth): SshConnection = connection
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val previousDeps = KeepAliveRuntime.deps
        val oldDeps = KeepAliveRuntime.GraphDeps(transport, null, null, old, null)
        try {
            KeepAliveRuntime.deps = oldDeps
            val sessions = KeepAliveRuntime.sessionsController()
            val connected = CompletableDeferred<app.skerry.ui.terminal.TerminalScreenState>()
            val id = sessions.open(null, "host", "host", target, SshAuth.Password("test")) { connected.complete(it) }
            try {
                runCurrent()
                assertTrue(connection.opening.isCompleted)
                val pane = checkNotNull(sessions.activeSession)
                assertIs<ConnectionUiState.Connecting>(pane.controller.uiState)
                val fresh = handoff.replace { SnapshotVault(disk) }
                assertFailsWith<CancellationException> { old.transaction { Unit } }
                assertSame(oldDeps, KeepAliveRuntime.deps)

                connection.allowShell.complete(Unit)
                val terminal = connected.await()

                assertIs<ConnectionUiState.Connected>(pane.controller.uiState)
                assertTrue(connection.isConnected)

                KeepAliveRuntime.deps = KeepAliveRuntime.GraphDeps(transport, null, null, fresh, null)
                fresh.unlock(charArrayOf())
                terminal.typeInput("echo new", guarded = false)
                terminal.typeInput("\r", guarded = false)
                runCurrent()
                assertEquals(setOf("echo new"), terminal.executedCommands)
                assertEquals(saved, VaultTerminalHistoryStore(fresh).load(key))
            } finally {
                sessions.close(id)
                runCurrent()
            }
        } finally {
            KeepAliveRuntime.deps = previousDeps
            Dispatchers.resetMain()
        }
    }

    @Test
    fun replacementWaitsForAnEnteredWriteEvenAfterTheOldActivityCancels() = runTest {
        val disk = SnapshotFile()
        val oldBacking = SnapshotVault(disk)
        val handoff = AndroidVaultHandoff()
        val old = handoff.replace { oldBacking }
        old.unlock(charArrayOf())

        val enteredWrite = CompletableDeferred<Unit>()
        val releaseWrite = CountDownLatch(1)
        val enteredBarrier = CompletableDeferred<Unit>()
        val constructed = CompletableDeferred<Unit>()
        try {
            oldBacking.beforeWrite = {
                enteredWrite.complete(Unit)
                check(releaseWrite.await(10, TimeUnit.SECONDS))
            }
            val oldActivity = launch(Dispatchers.IO) {
                old.transaction { old.putAll(listOf(VaultWrite("first", RecordType.HOST, byteArrayOf()))) }
            }
            enteredWrite.await()
            oldActivity.cancel()
            oldBacking.beforeTransaction = { enteredBarrier.complete(Unit) }
            val abandonedStartup = launch(Dispatchers.IO) {
                handoff.replace {
                    constructed.complete(Unit)
                    SnapshotVault(disk)
                }
            }
            enteredBarrier.await()
            assertFalse(constructed.isCompleted)
            abandonedStartup.cancel()
            releaseWrite.countDown()
            oldActivity.join()
            abandonedStartup.join()
            assertFalse(constructed.isCompleted)

            val fresh = handoff.replace { SnapshotVault(disk) }
            assertFalse(old.isUnlocked)
            assertFalse(fresh.isUnlocked)
            val oldPassword = "old owner".toCharArray()
            assertFailsWith<CancellationException> { old.unlock(oldPassword) }
            assertTrue(oldPassword.all { it == ' ' })
            assertFailsWith<CancellationException> { old.transaction { Unit } }
            assertFailsWith<CancellationException> { old.reset() }
            fresh.unlock(charArrayOf())
            fresh.put("second", RecordType.HOST, byteArrayOf())
            assertEquals(setOf("first", "second"), disk.ids)
        } finally {
            releaseWrite.countDown()
        }
    }

    private class SnapshotFile {
        var records = emptyMap<String, VaultRecord>()
        val ids: Set<String> get() = records.keys
    }

    private class PendingShellConnection : SshConnection {
        val opening = CompletableDeferred<Unit>()
        val allowShell = CompletableDeferred<Unit>()
        override var isConnected = true
            private set

        override suspend fun openShell(size: PtySize, term: String): ShellChannel {
            opening.complete(Unit)
            allowShell.await()
            return object : ShellChannel {
                override val isOpen: Boolean get() = isConnected
                override val output = flow<ByteArray> { awaitCancellation() }
                override suspend fun write(data: ByteArray) = Unit
                override suspend fun resize(size: PtySize) = Unit
                override suspend fun close() = Unit
            }
        }

        override suspend fun disconnect() {
            isConnected = false
        }

        override suspend fun exec(command: String) = error("unused")
        override suspend fun openSftp() = error("unused")
        override suspend fun forwardLocal(spec: LocalForwardSpec) = error("unused")
        override suspend fun forwardRemote(spec: RemoteForwardSpec) = error("unused")
        override suspend fun forwardDynamic(spec: DynamicForwardSpec) = error("unused")
    }

    /** Models FileVault's lock, per-instance unlocked cache and whole-file replacement. */
    private class SnapshotVault(private val disk: SnapshotFile) : Vault {
        private val monitor = Any()
        private var cached: Map<String, VaultRecord>? = null
        var beforeTransaction: () -> Unit = {}
        var beforeWrite: () -> Unit = {}

        override fun <T> transaction(block: () -> T): T {
            beforeTransaction()
            return synchronized(monitor, block)
        }

        override val isUnlocked: Boolean get() = synchronized(monitor) { cached != null }
        override val historyGeneration: String get() = "same-file"
        override fun exists() = true
        override fun unlock(password: CharArray) = synchronized(monitor) {
            cached = disk.records
            UnlockResult.Success
        }
        override fun lock() = synchronized(monitor) { cached = null }
        override fun put(id: String, type: RecordType, payload: ByteArray) {
            putAll(listOf(VaultWrite(id, type, payload)))
        }
        override fun putAll(writes: List<VaultWrite>) = synchronized(monitor) {
            val next = checkNotNull(cached) + writes.associate { write ->
                write.id to VaultRecord(write.id, write.type, 1, "", "", write.deleted, write.payload.copyOf())
            }
            beforeWrite()
            disk.records = next
            cached = next
        }
        override fun create(password: CharArray) = error("unused")
        override fun unlockWithDataKey(dataKey: DataKey) = error("unused")
        override fun exportDataKey() = error("unused")
        override fun adoptDataKey(newDataKey: DataKey, password: CharArray) = error("unused")
        override fun reset() = error("retired owner must not reset the file")
        override fun privateRecordId(type: RecordType, identity: String) = identity
        override fun records() = synchronized(monitor) { checkNotNull(cached).values.toList() }
        override fun syncMeta() = null
        override fun mergeRemote(remote: List<VaultRecord>) = error("unused")
        override fun openPayload(id: String) = synchronized(monitor) { checkNotNull(cached)[id]?.blob?.copyOf() }
        override fun remove(id: String) = error("unused")
        override fun changePassword(oldPassword: CharArray, newPassword: CharArray) = error("unused")
        override fun verifyPassword(password: CharArray) = error("unused")
    }
}
