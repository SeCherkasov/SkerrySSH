package app.skerry.ui.terminal

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalInputRejectionTest {
    @Test
    fun rejectedPasteIsReportedWithoutMirroringOrPartialWrites() = runTest {
        val peer = BackgroundTestSession()
        val terminal = TerminalScreenState(peer, backgroundScope)
        val mirrored = mutableListOf<String>()
        terminal.inputMirror = { text, _ -> mirrored += text }
        terminal.paste("界".repeat(INPUT_BACKLOG_BYTES / 3 + 1))
        assertEquals(1L, terminal.rejectedInput)
        terminal.typeInput("ok")
        testScheduler.runCurrent()
        assertEquals(listOf("ok"), peer.sent)
        assertEquals(listOf("ok"), mirrored)
    }

    @Test
    fun cancelledWriterRefusesFurtherInputAndDiscardsItsQueue() = runTest {
        val outbound = TerminalOutbound()
        val sent = mutableListOf<String>()
        val job = backgroundScope.launch {
            outbound.drainTo { sent += it.decodeToString() }
        }
        testScheduler.runCurrent()
        assertTrue(outbound.sendInput("old"))
        job.cancel()
        testScheduler.runCurrent()
        assertFalse(outbound.sendInput("late"))
        assertTrue(sent.isEmpty())
    }
}
