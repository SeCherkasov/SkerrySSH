package app.skerry.ui.remote

import app.skerry.shared.graphics.RemoteDesktopSession
import app.skerry.shared.graphics.RemoteKeyEvent
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * One ordered writer per session. At most [MAX_PENDING] queued events plus the one being
 * written. A stalled transport must not accumulate moves or silently lose a release:
 * if another edge cannot fit, retire the session through [onOverload].
 */
internal class RemoteInputActor(
    private val session: RemoteDesktopSession,
    private val onOverload: () -> Unit,
) {
    sealed interface Write
    data class PointerWrite(val x: Int, val y: Int, val mask: Int, val wheel: Boolean = false) : Write
    data class KeyWrite(val event: RemoteKeyEvent, val down: Boolean) : Write
    data class LockWrite(val keys: LockKeys) : Write

    private class Move(val pointer: PointerWrite) : Write

    private val lock = SynchronizedObject()
    private val pending = ArrayDeque<Write>()
    private val ready = Channel<Unit>(Channel.CONFLATED)
    private var stopped = false
    private var submittedMask = 0
    private var lastMoveAt: TimeSource.Monotonic.ValueTimeMark? = null

    internal val pendingCount get() = synchronized(lock) { pending.size }

    fun submit(write: Write) {
        val overflow = synchronized(lock) {
            if (stopped) return
            val event = classify(write)
            if (event is Move && pending.lastOrNull() is Move) pending.removeLast()
            if (pending.size == MAX_PENDING) {
                stopped = true
                pending.clear()
                true
            } else {
                pending.addLast(event)
                false
            }
        }
        if (overflow) onOverload() else ready.trySend(Unit)
    }

    /** Compare against submitted state. A drag may replace another drag, never its initial press. */
    private fun classify(write: Write): Write {
        if (write !is PointerWrite || write.wheel) return write
        if (write.mask == submittedMask) return Move(write)
        submittedMask = write.mask and BUTTONS_ONLY
        return write
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            pending.clear()
        }
        ready.cancel()
    }

    suspend fun run() {
        try {
            while (ready.receiveCatching().isSuccess) drainPending()
        } finally {
            stop()
        }
    }

    private suspend fun drainPending() {
        while (true) {
            currentCoroutineContext().ensureActive()
            when (val event = synchronized(lock) { pending.removeFirstOrNull() } ?: break) {
                is Move -> sendMove(event)
                is PointerWrite -> sendPointer(event)
                is KeyWrite -> session.sendKey(event.event, event.down)
                is LockWrite -> session.syncLockKeys(event.keys.scroll, event.keys.num, event.keys.caps)
            }
        }
    }

    private suspend fun sendPointer(event: PointerWrite) = session.sendPointer(event.x, event.y, event.mask)

    private suspend fun sendMove(first: Move) {
        val since = lastMoveAt?.elapsedNow()
        if (since != null && since < MOVE_INTERVAL && synchronized(lock) { pending.isEmpty() }) {
            delay(MOVE_INTERVAL - since)
        }
        // While pacing, a newer position may have arrived before the next edge.
        val move = synchronized(lock) {
            if (stopped) return
            if (pending.firstOrNull() is Move) pending.removeFirst() as Move else first
        }
        lastMoveAt = TimeSource.Monotonic.markNow()
        sendPointer(move.pointer)
    }

    companion object {
        const val MAX_PENDING = 1024
        private val MOVE_INTERVAL = 8.milliseconds
        private const val BUTTONS_ONLY = 0b110000111
    }
}
