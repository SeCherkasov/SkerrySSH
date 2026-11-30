package app.skerry.ui.terminal

import app.skerry.shared.ssh.PtySize
import app.skerry.shared.terminal.TerminalSession
import app.skerry.shared.terminal.TerminalState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A session that never speaks back, and keeps what was typed at it. Shared by the IME tests. */
internal class SilentSession : TerminalSession {
    private val bytes = StringBuilder()

    fun sent(): String = bytes.toString()

    override val state: StateFlow<TerminalState> = MutableStateFlow(TerminalState.Open)
    override val output: Flow<ByteArray> = MutableSharedFlow()
    override suspend fun send(data: ByteArray) {
        bytes.append(data.decodeToString())
    }
    override suspend fun resize(size: PtySize) = Unit
    override suspend fun close() = Unit
}
