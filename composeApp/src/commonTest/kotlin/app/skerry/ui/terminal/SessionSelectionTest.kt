package app.skerry.ui.terminal

import app.skerry.shared.terminal.TerminalEmulator
import app.skerry.shared.terminal.TerminalPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionSelectionTest {
    @Test
    fun wrappedWideRowsSelectTheSameTextInBothDirections() {
        val em = TerminalEmulator(5, 3)
        em.feed("ab界cdef\r\nghi".encodeToByteArray())
        val source = SessionSelection { em.lines }
        source.selectWordAt(TerminalPos(1, 1))
        assertEquals("def", source.selectedText())
        source.selectLineAt(TerminalPos(0, 0))
        assertEquals("ab界c", source.selectedText())
        val start = TerminalPos(0, 0)
        val end = TerminalPos(2, 3)
        source.beginSelection(end)
        source.extendSelection(start)
        assertEquals("ab界cdef\nghi", source.selectedText())
        source.beginSelection(start)
        source.extendSelection(end)
        assertEquals("ab界cdef\nghi", source.capturePrimarySelection())
        val replacement = SessionSelection { em.lines }
        replacement.extendSelection(end)
        assertNull(replacement.selectedText())
        assertNull(replacement.primarySelection)
    }

    @Test
    fun oneGridSuppliesBothTheConcealmentCheckAndThePath() {
        val plain = TerminalEmulator().apply { feed("/tmp/demo".encodeToByteArray()) }.lines
        val hidden = TerminalEmulator().apply { feed("/tmp/\u001b[8mdemo".encodeToByteArray()) }.lines
        var reads = 0
        val source = SessionSelection { if (reads++ == 0) plain else hidden }
        source.beginSelection(TerminalPos(0, 0))
        source.extendSelection(TerminalPos(0, 9))
        assertEquals("/tmp/demo", source.selectedPath())
        assertEquals(1, reads)
        assertNull(source.selectedPath())
        assertEquals("/tmp/••••", source.selectedCopyText())
        source.clearSelection()
        assertNull(source.selectedPath())
    }
}
