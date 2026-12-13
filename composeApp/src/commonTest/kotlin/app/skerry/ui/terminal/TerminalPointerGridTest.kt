package app.skerry.ui.terminal

import app.skerry.shared.terminal.MouseButton
import app.skerry.shared.terminal.MouseEventType
import app.skerry.shared.terminal.TerminalPos
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TerminalPointerGridTest {
    @Test
    fun mouseReportsAndSelectionUseTheSameCellAfterScrollingAndChangingFontSize() = runTest {
        val session = BackgroundTestSession()
        val state = TerminalScreenState(session, backgroundScope)
        session.chunks.send(("line\r\n".repeat(60) + "last\u001b[?1000h\u001b[?1006h").encodeToByteArray())
        testScheduler.runCurrent()
        assertTrue(state.historyRows > 0)
        for (size in listOf(8f, 13f)) {
            val metrics = TerminalMetrics(size, size * 2)
            val grid = TerminalPointerGrid(state, metrics)
            val x = size * 2.5f
            for (offset in listOf(0, 3)) {
                val row = state.historyRows + offset
                val y = (row + 0.5f) * metrics.cellHeight
                val pos = grid.posAt(x, y)
                assertEquals(TerminalPos(row, 2), pos)
                state.selectWordAt(pos)
                assertEquals("line", state.selectedText())
                assertTrue(grid.reportMouseAt(MouseButton.Left, MouseEventType.Press, x, y))
                testScheduler.runCurrent()
                assertEquals("\u001b[<0;3;${offset + 1}M", session.sent.last())
            }
        }
    }
}
