package app.skerry.ui.terminal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class TerminalBacklogTest {
    @Test
    fun stalledWriterBoundsWholePastesIncludingTheWriteInFlight() = runTest {
        val outbound = TerminalOutbound()
        val resume = CompletableDeferred<Unit>()
        val sent = mutableListOf<Int>()
        backgroundScope.launch {
            outbound.drainTo { data ->
                resume.await()
                sent += data.size
            }
        }
        val paste = "x".repeat(256 * 1024)
        outbound.sendInput(paste)
        testScheduler.runCurrent()
        repeat(31) { outbound.sendInput(paste) }
        outbound.reply(byteArrayOf(1))
        resume.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(List(4) { paste.length } + 1, sent)
    }
}
