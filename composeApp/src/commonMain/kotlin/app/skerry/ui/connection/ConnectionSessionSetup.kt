package app.skerry.ui.connection

import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshTarget
import app.skerry.shared.ssh.ShellChannel
import app.skerry.shared.terminal.ShellTerminalSession
import app.skerry.shared.terminal.TerminalHistoryStore
import app.skerry.ui.terminal.TerminalScreenState
import app.skerry.ui.terminal.TerminalSessionPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Builds terminals without publishing them or adopting the session's resources. */
internal class ConnectionSessionSetup(
    private val scope: CoroutineScope,
    private val history: TerminalHistoryStore?,
    private val terminalPrefs: () -> TerminalSessionPrefs,
    private val historyDispatcher: CoroutineDispatcher,
) {
    private companion object {
        val historyWrites = Mutex()
    }

    /**
     * The terminal for a session just opened on [channel]: the emulator's settings snapshotted at
     * connect time (they apply to the new session; an open one keeps its own), this host's command
     * history under [historyKey] with the hook that persists it, and the sudo offer built from the
     * credential the connection is actually using (see [sudoOfferFor]).
     */
    suspend fun newTerminal(
        target: SshTarget,
        auth: SshAuth,
        channel: ShellChannel,
        sScope: CoroutineScope,
        historyKey: String,
    ): TerminalScreenState {
        val historySession = history?.let { store ->
            historyWrites.withLock {
                withContext(historyDispatcher) { store.openSession(historyKey, "${target.username}@${target.host}") }
            }
        }
        val prefs = terminalPrefs()
        return TerminalScreenState(
            ShellTerminalSession(channel, sScope),
            sScope,
            backgroundWhenUnobserved = true,
            initialHistory = historySession?.commands.orEmpty(),
            scrollback = prefs.effectiveScrollback,
            cursorShape = prefs.cursorStyle.shape,
            cursorBlink = prefs.cursorStyle.blink,
            clipboardWriteEnabled = prefs.clipboardWriteEnabled,
            sudo = sudoOfferFor(target, auth, prefs.sudoPasswordEnabled),
            historyScope = scope,
            onHistoryEdit = historySession?.let { session ->
                { edits -> session.prepareBatch(edits)?.let(::queueHistoryWrite) ?: CompletableDeferred(false) }
            },
        )
    }

    private fun queueHistoryWrite(write: () -> Boolean): Deferred<Boolean> {
        // Take a queue position on the caller, then do file work on the worker.
        return scope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                historyWrites.withLock { withContext(historyDispatcher) { write() } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

}
