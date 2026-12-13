package app.skerry.ui.connection

import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshTarget
import app.skerry.shared.ssh.ShellChannel
import app.skerry.shared.terminal.ShellTerminalSession
import app.skerry.shared.terminal.TerminalHistoryStore
import app.skerry.ui.terminal.TerminalScreenState
import app.skerry.ui.terminal.TerminalSessionPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Builds terminals without publishing them or adopting the session's resources. */
internal class ConnectionSessionSetup(
    private val scope: CoroutineScope,
    private val history: TerminalHistoryStore?,
    private val terminalPrefs: () -> TerminalSessionPrefs,
) {
    /**
     * The terminal for a session just opened on [channel]: the emulator's settings snapshotted at
     * connect time (they apply to the new session; an open one keeps its own), this host's command
     * history under [historyKey] with the hook that persists it, and the sudo offer built from the
     * credential the connection is actually using (see [sudoOfferFor]).
     */
    fun newTerminal(
        target: SshTarget,
        auth: SshAuth,
        channel: ShellChannel,
        sScope: CoroutineScope,
        historyKey: String,
    ): TerminalScreenState {
        val prefs = terminalPrefs()
        return TerminalScreenState(
            ShellTerminalSession(channel, sScope),
            sScope,
            backgroundWhenUnobserved = true,
            initialHistory = history?.load(historyKey).orEmpty(),
            scrollback = prefs.effectiveScrollback,
            cursorShape = prefs.cursorStyle.shape,
            cursorBlink = prefs.cursorStyle.blink,
            clipboardWriteEnabled = prefs.clipboardWriteEnabled,
            sudo = sudoOfferFor(target, auth, prefs.sudoPasswordEnabled),
            onHistoryChanged = history?.let { store ->
                // Moves the write off the UI thread onto the controller's scope (Default): commands
                // are infrequent and the write is small. The label rides along so the command
                // palette can name the host a command came from.
                val label = "${target.username}@${target.host}"
                { snapshot -> scope.launch { store.save(historyKey, snapshot, label) } }
            },
        )
    }

}
