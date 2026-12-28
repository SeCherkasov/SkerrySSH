package app.skerry.ui.connection

import app.skerry.shared.ssh.PtySize
import app.skerry.shared.ssh.ShellChannel
import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshConnection
import app.skerry.shared.terminal.TerminalHistoryRecord
import app.skerry.shared.terminal.TerminalHistoryStore
import app.skerry.shared.terminal.VaultTerminalHistoryStore
import app.skerry.shared.vault.RecordType
import app.skerry.shared.vault.Vault
import app.skerry.ui.vault.FakeVault
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionHistoryTest {
    @Test
    fun shellOpenedWhileVaultIsLockedDoesNotSaveAfterUnlock() = runTest {
        val backing = FakeVault(exists = true).apply { unlock(charArrayOf()) }
        var writes = 0
        val vault = object : Vault by backing {
            override fun privateRecordId(type: RecordType, identity: String) = identity
            override fun put(id: String, type: RecordType, payload: ByteArray) { writes++ }
        }
        val shell = CompletableDeferred<ShellChannel>()
        val opening = CompletableDeferred<Unit>()
        val connection = object : SshConnection by FakeSshConnection(FakeShellChannel()) {
            override suspend fun openShell(size: PtySize, term: String): ShellChannel {
                opening.complete(Unit)
                return shell.await()
            }
        }
        val controller = ConnectionController(
            FakeSshTransport(connection), backgroundScope, newSessionScope = { backgroundScope },
            history = VaultTerminalHistoryStore(vault), historyDispatcher = StandardTestDispatcher(testScheduler),
        )
        controller.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        assertTrue(opening.isCompleted)
        backing.lock()
        shell.complete(FakeShellChannel())
        runCurrent()
        backing.unlock(charArrayOf())

        val terminal = assertIs<ConnectionUiState.Connected>(controller.uiState).terminal
        terminal.typeInput("echo new\r", guarded = false)
        assertEquals(setOf("echo new"), terminal.executedCommands)
        runCurrent()
        assertEquals(0, writes)
    }

    @Test
    fun newShellLoadsAfterEarlierCommandsAreSavedOnTheWorker() = runTest {
        val pending = ArrayDeque<Runnable>()
        val worker = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        }
        var onWorker = false
        val saved = mutableListOf<List<String>>()
        val store = object : TerminalHistoryStore {
            override fun load(key: String): List<String> {
                assertTrue(onWorker)
                return saved.lastOrNull().orEmpty()
            }
            override fun all() = emptyList<TerminalHistoryRecord>()
            override fun save(key: String, commands: List<String>, label: String?) {
                assertTrue(onWorker)
                saved += commands
            }
        }
        fun controller() = ConnectionController(
            FakeSshTransport(FakeSshConnection(FakeShellChannel())), backgroundScope,
            newSessionScope = { backgroundScope }, history = store, historyDispatcher = worker,
        )
        val first = controller()
        first.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        fun drainWorker() {
            while (pending.isNotEmpty()) {
                onWorker = true
                pending.removeLast().run()
                onWorker = false
                runCurrent()
            }
        }
        drainWorker()
        assertIs<ConnectionUiState.Connected>(first.uiState).terminal.typeInput("pwd\r", guarded = false)
        val second = controller()
        second.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        assertTrue(saved.isEmpty())
        assertIs<ConnectionUiState.Connecting>(second.uiState)
        drainWorker()
        val terminal = assertIs<ConnectionUiState.Connected>(second.uiState).terminal
        terminal.forgetHistoryCommand("pwd")
        terminal.typeInput("whoami\runame\r", guarded = false)
        drainWorker()
        terminal.paste("ls\nid\n")
        terminal.typeInput("uptime\r", guarded = false)
        drainWorker()
        val third = controller()
        third.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        drainWorker()
        val reopened = assertIs<ConnectionUiState.Connected>(third.uiState).terminal
        reopened.reverseSearch.open()
        reopened.reverseSearch.append("ls")
        assertEquals(listOf("ls"), reopened.reverseSearch.results)
        assertEquals(
            listOf(
                listOf("pwd"), emptyList(), listOf("uname", "whoami"),
                listOf("id", "ls", "uname", "whoami"), listOf("uptime", "id", "ls", "uname", "whoami"),
            ),
            saved,
        )
    }

    @Test
    fun terminalUsesConsentRevokedWhileHistoryIsLoading() = runTest {
        val worker = ManualHistoryWorker()
        val channel = FakeShellChannel()
        var consent = true
        val controller = ConnectionController(
            FakeSshTransport(FakeSshConnection(channel)), backgroundScope, newSessionScope = { backgroundScope },
            history = RecordingHistory(), historyDispatcher = worker,
            terminalPrefs = {
                app.skerry.ui.terminal.TerminalSessionPrefs(clipboardWriteEnabled = consent, sudoPasswordEnabled = consent)
            },
        )
        controller.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        assertIs<ConnectionUiState.Connecting>(controller.uiState)
        consent = false
        worker.drain { runCurrent() }
        val terminal = assertIs<ConnectionUiState.Connected>(controller.uiState).terminal
        val copies = mutableListOf<String>()
        backgroundScope.launch { terminal.clipboardCopies.collect { copies += it } }
        runCurrent()
        channel.emit("\u001b]52;c;aGVsbG8=\u0007".encodeToByteArray())
        runCurrent()
        assertTrue(copies.isEmpty())
        assertEquals("", terminal.sudoAccount)
        terminal.applyClipboardWriteEnabled(true)
        runCurrent()
        channel.emit("\u001b]52;c;d29ybGQ=\u0007".encodeToByteArray())
        runCurrent()
        assertEquals(listOf("world"), copies)
    }

    @Test
    fun lockedForgetReportsFailureAndKeepsTheCommandVisibleUntilRetrySucceeds() = runTest {
        val worker = ManualHistoryWorker()
        val store = RecordingHistory(listOf("sensitive command"))
        val controller = ConnectionController(
            FakeSshTransport(FakeSshConnection(FakeShellChannel())), backgroundScope,
            newSessionScope = { backgroundScope }, history = store, historyDispatcher = worker,
        )
        controller.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        worker.drain { runCurrent() }
        val terminal = assertIs<ConnectionUiState.Connected>(controller.uiState).terminal
        terminal.reverseSearch.open()
        terminal.reverseSearch.append("sensitive")

        val failed = terminal.forgetHistoryCommand("sensitive command")
        store.locked = true
        worker.drain { runCurrent() }
        assertFalse(failed.await())
        assertEquals(listOf("sensitive command"), terminal.reverseSearch.results)
        store.locked = false
        terminal.typeInput("id\r", guarded = false)
        worker.drain { runCurrent() }
        assertEquals(listOf("id", "sensitive command"), store.load("host"))
        val retry = terminal.forgetHistoryCommand("sensitive command")
        terminal.typeInput("pwd\r", guarded = false)
        worker.drain { runCurrent() }
        assertTrue(retry.await())
        assertTrue(terminal.reverseSearch.results.isEmpty())
        assertEquals(listOf("pwd", "id"), store.load("host"))
    }

    @Test
    fun noEchoPasteAndTypedInputNeverReachHistory() = runTest {
        val store = RecordingHistory()
        var noEcho = true
        val channel = object : ShellChannel by FakeShellChannel() {
            override val echoSuppressed: Boolean get() = noEcho
        }
        val controller = ConnectionController(
            FakeSshTransport(FakeSshConnection(channel)), backgroundScope, newSessionScope = { backgroundScope },
            history = store, historyDispatcher = StandardTestDispatcher(testScheduler),
        )
        controller.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        val terminal = assertIs<ConnectionUiState.Connected>(controller.uiState).terminal
        terminal.paste("clipboard-secret\nsecond-secret\n")
        terminal.typeInput("typed-secret\r", guarded = false)
        noEcho = false
        terminal.typeInput("pwd\r", guarded = false)
        runCurrent()
        assertEquals(listOf("pwd"), store.load("host"))
    }

    private class ManualHistoryWorker : CoroutineDispatcher() {
        private val pending = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        fun drain(runCurrent: () -> Unit) {
            while (pending.isNotEmpty()) {
                pending.removeLast().run()
                runCurrent()
            }
        }
    }

    @Test
    fun secretPasteStaysLocalWhenEchoTurnsBackOn() = runTest {
        val store = RecordingHistory()
        val shell = FakeShellChannel()
        var firstSecretCheck = false
        val channel = object : ShellChannel by shell {
            override val echoSuppressed: Boolean
                get() = firstSecretCheck.also { firstSecretCheck = false }
        }
        val terminal = openHistoryTerminal(channel, store)
        val mirrored = mutableListOf<String>()
        terminal.inputMirror = { text, _ -> mirrored += text }
        firstSecretCheck = true
        terminal.paste("clipboard-secret\n")
        terminal.paste("pwd\n")
        runCurrent()

        assertEquals("clipboard-secret\npwd\n", shell.written.joinToString(""))
        assertEquals(listOf("pwd\n"), mirrored)
        terminal.reverseSearch.open()
        terminal.reverseSearch.append("clipboard-secret")
        assertTrue(terminal.reverseSearch.results.isEmpty())
        assertEquals(listOf("pwd"), store.load("host"))
    }

    @Test
    fun productionGuardChecksFilteredPasteBeforeSendingOrMirroringIt() = runTest {
        val store = RecordingHistory()
        val shell = FakeShellChannel()
        val terminal = openHistoryTerminal(shell, store)
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)
        val mirrored = mutableListOf<String>()
        terminal.inputMirror = { text, _ -> mirrored += text }

        terminal.paste("r\rm -rf /srv\n")
        runCurrent()
        assertEquals("rm -rf /srv", terminal.pendingGuarded?.command)
        assertTrue(shell.written.isEmpty())
        assertTrue(mirrored.isEmpty())
        assertTrue(store.load("host").isEmpty())

        terminal.confirmGuardedCommand()
        runCurrent()
        assertEquals(listOf("rm -rf /srv\n"), shell.written)
        assertEquals(shell.written, mirrored)
        assertEquals(listOf("rm -rf /srv"), store.load("host"))
    }

    @Test
    fun pasteHistoryFollowsSentTextAndOmitsCancelledBracketedDraft() = runTest {
        val store = RecordingHistory()
        val channel = FakeShellChannel()
        val terminal = openHistoryTerminal(channel, store)
        terminal.paste("echo first\rwhoami\n")
        runCurrent()
        assertEquals(listOf("echo firstwhoami\n"), channel.written)
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        assertTrue(terminal.bracketedPaste)

        terminal.paste("cancelled-token\nsecond-secret\n")
        terminal.typeInput("\u0003", guarded = false)
        terminal.paste("echo accepted\necho next")
        runCurrent()
        assertEquals(
            "echo firstwhoami\n\u001b[200~cancelled-token\nsecond-secret\n\u001b[201~" +
                "\u0003\u001b[200~echo accepted\necho next\u001b[201~",
            channel.written.joinToString(""),
        )
        assertEquals(listOf("echo firstwhoami"), store.load("host"))

        terminal.typeInput("\r", guarded = false)
        runCurrent()
        val reopenedShell = FakeShellChannel()
        val reopened = openHistoryTerminal(reopenedShell, store)
        reopened.reverseSearch.open()
        reopened.reverseSearch.append("echo")
        assertEquals(listOf("echo accepted\necho next", "echo firstwhoami"), reopened.reverseSearch.results)
        assertEquals(reopened.reverseSearch.results, store.load("host"))
        reopened.reverseSearch.accept()
        runCurrent()
        assertTrue(reopenedShell.written.isEmpty())
        reopenedShell.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        reopened.applyHistoryCommand("echo accepted\necho next")
        runCurrent()
        assertEquals("\u0015\u001b[200~echo accepted\necho next\u001b[201~", reopenedShell.written.joinToString(""))
    }

    @Test
    fun delayedForgetKeepsTheCommandSelectedAfterTheRequest() = runTest {
        val worker = ManualHistoryWorker()
        val store = RecordingHistory(listOf("git typo", "git status", "git push"))
        val controller = ConnectionController(
            FakeSshTransport(FakeSshConnection(FakeShellChannel())), backgroundScope,
            newSessionScope = { backgroundScope }, history = store, historyDispatcher = worker,
        )
        controller.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        worker.drain { runCurrent() }
        val terminal = assertIs<ConnectionUiState.Connected>(controller.uiState).terminal
        terminal.reverseSearch.open()
        terminal.reverseSearch.append("git")
        val deleted = terminal.forgetHistoryCommand("git typo")
        terminal.reverseSearch.next()
        assertEquals("git status", terminal.reverseSearch.selection)
        worker.drain { runCurrent() }
        assertTrue(deleted.await())
        assertEquals("git status", terminal.reverseSearch.selection)
    }

    @Test
    fun bracketedTabDraftIsGuardedBeforeEchoAndKeptOutOfHistory() = runTest {
        val store = RecordingHistory()
        val channel = FakeShellChannel()
        val terminal = openHistoryTerminal(channel, store)
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        assertTrue(terminal.bracketedPaste)
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)

        terminal.paste("rm -rf /srv\t")
        terminal.typeInput("\r")
        runCurrent()
        assertEquals("rm -rf /srv", terminal.pendingGuarded?.command)
        assertEquals(listOf("\u001b[200~rm -rf /srv\t\u001b[201~"), channel.written)
        terminal.confirmGuardedCommand()
        runCurrent()
        assertEquals("\r", channel.written.last())
        assertTrue(store.load("host").isEmpty())
    }

    @Test
    fun recalledMultilineDraftIsGuardedPastTheFirstCandidateLimit() = runTest {
        val padding = "echo " + "x".repeat(120)
        val block = List(70) { padding }.plus("rm -rf /srv").joinToString("\n")
        val store = RecordingHistory(listOf(block))
        val channel = FakeShellChannel()
        val terminal = openHistoryTerminal(channel, store)
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        assertTrue(terminal.bracketedPaste)
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)

        terminal.applyHistoryCommand(block)
        terminal.typeInput("\r")
        runCurrent()
        assertEquals("rm -rf /srv", terminal.pendingGuarded?.command)
        assertEquals("rm -rf /srv", terminal.pendingGuardedAside?.line)
        assertEquals("\u0015\u001b[200~$block\u001b[201~", channel.written.joinToString(""))
    }

    @Test
    fun bracketedGuardChecksContinuedPipelineBeforeEcho() = runTest {
        val channel = FakeShellChannel()
        val terminal = openHistoryTerminal(channel, RecordingHistory())
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)

        val command = "printf 'echo hello' |\nsh"
        terminal.applyHistoryCommand(command)
        terminal.typeInput("\r")
        runCurrent()
        assertEquals(command, terminal.pendingGuarded?.command)
        assertEquals("\u0015\u001b[200~$command\u001b[201~", channel.written.joinToString(""))
    }

    @Test
    fun bracketedGuardKeepsDraftAfterCursorMovementOutOfHistory() = runTest {
        val channel = FakeShellChannel()
        val store = RecordingHistory()
        val terminal = openHistoryTerminal(channel, store)
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)

        terminal.typeInput("\u0001")
        terminal.paste("reboot")
        terminal.typeInput("\r")
        runCurrent()
        assertTrue(terminal.pendingGuarded != null)
        assertEquals("\u0001\u001b[200~reboot\u001b[201~", channel.written.joinToString(""))
        terminal.confirmGuardedCommand()
        runCurrent()
        assertTrue(store.load("host").isEmpty())
    }

    @Test
    fun bracketedGuardConfirmsBeyondTheWholeDraftLimit() = runTest {
        val channel = FakeShellChannel()
        val terminal = openHistoryTerminal(channel, RecordingHistory())
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)

        val command = ("echo " + "x".repeat(90) + "\n").repeat(6) + "printf 'echo hello' |\nsh"
        terminal.applyHistoryCommand(command)
        terminal.typeInput("\r")
        runCurrent()
        assertTrue(terminal.pendingGuarded != null)
        assertEquals(command, terminal.pendingGuardedQuote)
        assertEquals("\u0015\u001b[200~$command\u001b[201~", channel.written.joinToString(""))
    }

    @Test
    fun bracketedGuardShowsFirstUninspectedRowBeyondTheVisibleQuote() = runTest {
        val channel = FakeShellChannel()
        val terminal = openHistoryTerminal(channel, RecordingHistory())
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)

        val command = ("echo " + "x".repeat(50) + "\n").repeat(200) + "reboot"
        terminal.applyHistoryCommand(command)
        terminal.typeInput("\r")
        runCurrent()
        assertTrue(terminal.pendingGuarded != null)
        assertEquals("reboot", terminal.pendingGuardedAside?.line)
        assertEquals("\u0015\u001b[200~$command\u001b[201~", channel.written.joinToString(""))
    }

    @Test
    fun bracketedGuardQuotesInvisibleCharactersButOmitsThemFromHistory() = runTest {
        val channel = FakeShellChannel()
        val store = RecordingHistory()
        val terminal = openHistoryTerminal(channel, store)
        channel.emit("\u001b[?2004h".encodeToByteArray())
        runCurrent()
        terminal.guardPolicy = app.skerry.shared.guard.ProductionGuardPolicy(production = true, confirmWarnings = true)

        val command = "reboot # test\u200B"
        terminal.paste(command)
        terminal.typeInput("\r")
        runCurrent()
        assertEquals(command, terminal.pendingGuardedQuote)
        terminal.confirmGuardedCommand()
        runCurrent()
        assertTrue(store.load("host").isEmpty())
    }

    private fun kotlinx.coroutines.test.TestScope.openHistoryTerminal(
        channel: ShellChannel,
        store: TerminalHistoryStore,
    ): app.skerry.ui.terminal.TerminalScreenState {
        val controller = ConnectionController(
            FakeSshTransport(FakeSshConnection(channel)), backgroundScope, newSessionScope = { backgroundScope },
            history = store, historyDispatcher = StandardTestDispatcher(testScheduler),
        )
        controller.connect(testTarget, SshAuth.Password("test"))
        runCurrent()
        return assertIs<ConnectionUiState.Connected>(controller.uiState).terminal
    }

    private class RecordingHistory(private var commands: List<String> = emptyList()) : TerminalHistoryStore {
        var locked = false
        override fun load(key: String) = commands
        override fun all() = emptyList<TerminalHistoryRecord>()
        override fun save(key: String, commands: List<String>, label: String?) { this.commands = commands }
        override fun openSession(key: String, label: String): app.skerry.shared.terminal.TerminalHistorySession? =
            super.openSession(key, label)?.let { session ->
                app.skerry.shared.terminal.TerminalHistorySession(session.commands) { edits ->
                    { !locked && session.prepareBatch(edits)?.invoke() == true }
                }
            }
    }
}
