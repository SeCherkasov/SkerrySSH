package app.skerry.ui.terminal

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * One FIFO per PTY. Charge both queued and in-flight payloads until the write completes.
 * Separate item limits also bound metadata when a stalled peer receives single-byte writes.
 * A batch may allocate one additional [OUTBOUND_BATCH_BYTES] scratch buffer.
 */
internal class TerminalOutbound(private val onRejected: () -> Unit = {}) {
    private class Item(val bytes: ByteArray, val reply: Boolean, val userInput: Boolean)

    private val lock = SynchronizedObject()
    private val ready = Channel<Unit>(Channel.CONFLATED)
    private val pending = ArrayDeque<Item>()
    private var stopped = false
    private val input = Budget(INPUT_BACKLOG_BYTES, 8192)
    private val replies = Budget(REPLY_BACKLOG_BYTES, 4096)

    private class Budget(private val limit: Int, private val items: Int) {
        private var bytes = 0
        private var count = 0

        fun reserve(size: Int): Boolean {
            if (size > limit - bytes || count >= items) return false
            bytes += size
            count++
            return true
        }

        fun release(size: Int) {
            bytes -= size
            count--
        }
    }

    fun send(bytes: ByteArray, userInput: Boolean = false): Boolean =
        offer(Item(bytes, reply = false, userInput = userInput)) || reject()

    fun sendInput(text: String): Boolean =
        if (text.length > INPUT_BACKLOG_BYTES) reject() else send(text.encodeToByteArray(), userInput = true)

    private fun reject(): Boolean {
        onRejected()
        return false
    }

    /** Ignore excess host queries independently of the user's backlog. */
    fun reply(bytes: ByteArray) {
        offer(Item(bytes, reply = true, userInput = false))
    }

    private fun budget(item: Item) = if (item.reply) replies else input

    private fun offer(item: Item): Boolean {
        if (item.bytes.isEmpty()) return true
        synchronized(lock) {
            if (stopped || !budget(item).reserve(item.bytes.size)) return false
            pending.addLast(item)
        }
        ready.trySend(Unit)
        return true
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            pending.clear()
        }
        ready.cancel()
    }

    /** Take whole items without waiting. A paste larger than one batch goes out alone. */
    private fun takeBatch(): List<Item> = synchronized(lock) {
        val first = pending.removeFirstOrNull() ?: return emptyList()
        var size = first.bytes.size
        if (size >= OUTBOUND_BATCH_BYTES || pending.isEmpty()) return listOf(first)
        buildList {
            add(first)
            while (pending.isNotEmpty() && pending.first().bytes.size <= OUTBOUND_BATCH_BYTES - size) {
                val next = pending.removeFirst()
                size += next.bytes.size
                add(next)
            }
        }
    }

    private fun payload(batch: List<Item>): ByteArray {
        if (batch.size == 1) return batch.first().bytes
        val bytes = ByteArray(batch.sumOf { it.bytes.size })
        var at = 0
        for (item in batch) {
            item.bytes.copyInto(bytes, at)
            at += item.bytes.size
        }
        return bytes
    }

    suspend fun drainTo(onUserInputWrite: () -> Unit = {}, write: suspend (ByteArray) -> Unit) {
        try {
            while (ready.receiveCatching().isSuccess) drainPending(onUserInputWrite, write)
        } finally {
            stop()
        }
    }

    private suspend fun drainPending(onUserInputWrite: () -> Unit, write: suspend (ByteArray) -> Unit) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = takeBatch()
            if (batch.isEmpty()) break
            val userInput = batch.any { it.userInput }
            if (userInput) onUserInputWrite()
            write(payload(batch))
            synchronized(lock) { batch.forEach { budget(it).release(it.bytes.size) } }
            if (userInput) onUserInputWrite()
        }
    }
}

internal const val INPUT_BACKLOG_BYTES = 1024 * 1024
internal const val OUTBOUND_BATCH_BYTES = 32 * 1024
internal const val REPLY_BACKLOG_BYTES = 64 * 1024
