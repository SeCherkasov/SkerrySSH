package app.skerry.shared.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TerminalCommandStreamTest {
    @Test
    fun splittingAtEveryBytePreservesTheGridModesTitleAndReplies() {
        val bytes = ("\u001b]2;Привет 🌎\u0007\u001b[22t\u001b]2;other\u001b\\\u001b[23t" +
            "\u001b[2;3H\u001b[1;38:2::7:8:9m界\u001b[?25;2004h\u001b[?1002h\u001b[6n" +
            "\u001b[?2004\$p\u001b]4;1;#123456\u001b\\\u001b[>c").encodeToByteArray()
        val expected = result(bytes)
        for (split in 0..bytes.size) {
            assertEquals(expected, result(bytes.copyOfRange(0, split), bytes.copyOfRange(split, bytes.size)), "split $split")
        }
        assertEquals(expected, result(*bytes.map { byteArrayOf(it) }.toTypedArray()))
    }

    private fun result(vararg chunks: ByteArray): List<Any> {
        val replies = mutableListOf<String>()
        val em = TerminalEmulator(12, 4, respond = { replies.add(it) })
        chunks.forEach(em::feed)
        return listOf(em.lines, em.cursorRow, em.cursorCol, em.title, em.paletteSnapshot(),
            em.bracketedPaste, em.mouseTracking, em.cursorVisible, replies)
    }

    @Test
    fun cancelledIncompleteAndOversizedSequencesRecoverAtTheNextCommand() {
        val em = TerminalEmulator(8, 2)
        em.feed("\u001b]2;kept\u0007\u001b]2;incomplete".encodeToByteArray())
        assertEquals("kept", em.title)
        em.feed("\u0018\u001b[99999\u001a\u001b]2;".encodeToByteArray())
        val block = ByteArray(4096) { 'x'.code.toByte() }
        repeat(1025) { em.feed(block) }
        em.feed("\u0007\u001b[1;1HOK".encodeToByteArray())
        assertEquals("x".repeat(256), em.title)
        assertTrue(em.lines.first().joinToString("") { it.text }.startsWith("OK"))
    }
}
