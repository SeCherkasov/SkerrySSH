package app.skerry.ui.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.skerry.shared.terminal.TermCell
import app.skerry.shared.terminal.TerminalPos
import app.skerry.shared.terminal.TerminalSelection
import app.skerry.shared.terminal.lineSelectionAt
import app.skerry.shared.terminal.wordSelectionAt

/** One selection per session. Each extraction takes a single immutable grid snapshot. */
internal class SessionSelection(private val grid: () -> List<List<TermCell>>) {
    var selection: TerminalSelection? by mutableStateOf(null)
        private set

    fun selectRange(range: TerminalSelection?) {
        selection = range?.takeIf { !it.isEmpty }
    }

    /** Start a selection at [pos] (mouse down): anchor and focus coincide, empty for now. */
    fun beginSelection(pos: TerminalPos) {
        selection = TerminalSelection(anchor = pos, focus = pos)
    }

    /** Extend the selection to [pos] (drag): moves focus, anchor stays put. */
    fun extendSelection(pos: TerminalPos) {
        selection = selection?.copy(focus = pos)
    }

    /**
     * Select the whole word under [pos] (long-press): the contiguous run of non-space (or space)
     * cells on the row ([wordSelectionAt]). An empty run does not set a selection.
     */
    fun selectWordAt(pos: TerminalPos) {
        selection = wordSelectionAt(grid(), pos).takeIf { !it.isEmpty }
    }

    /** Select the whole row under [pos] (mouse triple-click, [lineSelectionAt]). */
    fun selectLineAt(pos: TerminalPos) {
        selection = lineSelectionAt(grid(), pos).takeIf { !it.isEmpty }
    }

    /**
     * Move the selection's top-left bound to [pos] (dragging the start marker): the bottom-right
     * bound stays as anchor, the new position becomes focus. No-op without a selection.
     */
    fun moveSelectionStart(pos: TerminalPos) {
        selection = selection?.let { TerminalSelection(anchor = it.end, focus = pos) }
    }

    /**
     * Move the selection's bottom-right bound to [pos] (dragging the end marker): the top-left
     * bound stays as anchor, the new position becomes focus. No-op without a selection.
     */
    fun moveSelectionEnd(pos: TerminalPos) {
        selection = selection?.let { TerminalSelection(anchor = it.start, focus = pos) }
    }

    /** Clear the selection (click / new input). */
    fun clearSelection() {
        selection = null
    }

    fun selectedText(): String? = selection?.let { it.extract(grid()).ifEmpty { null } }

    fun selectedCopyText(): String? = selection?.let { it.extract(grid(), maskHidden = true).ifEmpty { null } }

    fun selectedFileLinkPath(): String? = selection?.let { fileLinkPathOfSelection(grid(), it) }

    fun selectedPath(): String? {
        val selected = selection ?: return null
        val screen = grid()
        if (!safePath(selected, screen)) return null
        return fileLinkPathOfSelection(screen, selected) ?: filePathFromSelection(selected.extract(screen))
    }

    /** Bound work on the UI thread and reject concealed cells before interpreting a selected path. */
    private fun safePath(selected: TerminalSelection, screen: List<List<TermCell>>): Boolean {
        if (selected.isEmpty) return false
        var cells = 0
        var textUnits = 0
        for (rowIndex in selected.start.row.coerceAtLeast(0)..selected.end.row.coerceAtMost(screen.lastIndex)) {
            val row = screen.getOrNull(rowIndex) ?: continue
            val from = (if (rowIndex == selected.start.row) selected.start.col else 0).coerceIn(0, row.size)
            val to = (if (rowIndex == selected.end.row) selected.end.col else row.size).coerceIn(from, row.size)
            cells += to - from
            if (cells > MAX_PATH_LENGTH * 2) return false
            for (col in from until to) {
                if (row[col].style.hidden) return false
                textUnits += row[col].text.length
                if (textUnits > MAX_PATH_LENGTH * 2) return false
            }
        }
        return true
    }

    /**
     * In-app PRIMARY buffer: text of the last mouse selection. Used for middle-click paste where
     * the system PRIMARY selection is unavailable (Wayland: AWT `getSystemSelection()`==null) —
     * paste then falls back to this instead of CLIPBOARD.
     */
    var primarySelection: String? = null
        private set

    /**
     * Capture the current selection as PRIMARY (called when a mouse selection completes). Returns
     * the saved text, or `null` if there is nothing to select (buffer is then left untouched).
     */
    fun capturePrimarySelection(): String? {
        val text = selectedCopyText() ?: return null
        primarySelection = text
        return text
    }
}
