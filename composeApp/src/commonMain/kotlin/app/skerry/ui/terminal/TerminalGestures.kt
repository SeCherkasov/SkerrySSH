package app.skerry.ui.terminal

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import app.skerry.shared.terminal.MouseButton
import app.skerry.shared.terminal.MouseEventType
import app.skerry.shared.terminal.MouseTracking
import app.skerry.shared.terminal.TerminalPos
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Max gap (ms) between clicks to count as double/triple click. */
private const val DOUBLE_CLICK_MS = 350

private const val HANDLE_TOUCH_RADIUS_DP = 22

/** The input surface is already in scrolled content coordinates, inside the viewport padding. */
internal class TerminalPointerGrid(private val state: TerminalScreenState, private val metrics: TerminalMetrics) {
    // Pointer coordinate → cell by plain arithmetic: pointerInput is after verticalScroll and padding,
    // so offset is already in content coordinates (with scroll, without padding). Column/row are clamped
    // to the actual grid so selection doesn't run past it.
    fun posAt(x: Float, y: Float): TerminalPos {
        val p = cellAtOffset(x, y, metrics)
        // A fresh snapshot (gestures run outside recomposition), not a captured composition-local.
        val snap = state.screen
        if (snap.isEmpty()) return p
        val row = p.row.coerceIn(0, snap.lastIndex)
        return TerminalPos(row, p.col.coerceIn(0, snap[row].size))
    }

    // Mouse report to the application by pointer coordinates. Pixels come from the same content
    // coordinate system as posAt (after verticalScroll/padding) and are passed separately — encodeMouseReport
    // uses them only in SGR-Pixels (1016); in cell modes they're ignored.
    fun reportMouseAt(
        button: MouseButton,
        type: MouseEventType,
        x: Float,
        y: Float,
        shift: Boolean = false,
        alt: Boolean = false,
        ctrl: Boolean = false,
    ): Boolean = state.reportMouse(
        button, type, posAt(x, y), shift, alt, ctrl,
        x.toInt().coerceAtLeast(0), (y - state.historyRows * metrics.cellHeight).toInt().coerceAtLeast(0),
    )
}

internal class TerminalHover(private val state: TerminalScreenState, private val pathsEnabled: Boolean) {
    var hoverPos by mutableStateOf<TerminalPos?>(null)
    var linkHover by mutableStateOf(false)
    var hoveredPath by mutableStateOf<HoveredPath?>(null)

    // Is there an openable link (OSC 8 or bare text URL) under this cell? Shares [openableLinkAt]
    // with the Ctrl+click handler, so the hand cursor appears exactly where a click would open.
    fun linkUnderPos(pos: TerminalPos): Boolean =
        openableLinkAt(state.screen, pos.row, pos.col) != null

    // The file-path span under this cell, or null. Only consulted after [linkUnderPos] says no: a
    // URL always wins, so a path is never offered where a link would open instead.
    fun filePathUnderPos(pos: TerminalPos): TextLinkSpan? {
        if (!pathsEnabled) return null
        val row = state.screen.getOrNull(pos.row) ?: return null
        return filePathSpanAt(row, pos.col)
    }

    // Recomputes both Ctrl+hover affordances (hand cursor, path underline) for [pos]. Called on
    // pointer move and on Ctrl press/release, so the cursor toggles without moving the mouse.
    fun updateHoverAffordance(pos: TerminalPos, ctrl: Boolean) {
        val onLink = ctrl && linkUnderPos(pos)
        val path = if (ctrl && !onLink) filePathUnderPos(pos) else null
        hoveredPath = path?.let { HoveredPath(pos.row, it) }
        linkHover = onLink || path != null
    }
}

/** Install pointer handlers after scrolling and padding. Keyboard focus policy stays with the screen. */
@Composable
internal fun Modifier.terminalGestures(
    state: TerminalScreenState,
    metrics: TerminalMetrics,
    hover: TerminalHover,
    closed: Boolean,
    touchInput: Boolean,
    funnelAvailable: Boolean,
    focusRequester: FocusRequester,
    imeFocusRequester: FocusRequester,
    openPath: ((String) -> Unit)?,
    paste: () -> Unit,
    copy: () -> Boolean,
    primary: () -> Unit,
    menu: () -> Unit,
): Modifier {
    val onOpenPath by rememberUpdatedState(openPath)
    val pastePrimaryOrClipboard by rememberUpdatedState(paste)
    val copySelection by rememberUpdatedState(copy)
    val publishPrimary by rememberUpdatedState(primary)
    val showCopyMenu by rememberUpdatedState(menu)
    val grid = remember(state, metrics) { TerminalPointerGrid(state, metrics) }
    val handleTouchRadiusPx = with(LocalDensity.current) { HANDLE_TOUCH_RADIUS_DP.dp.toPx() }
    val textToolbar = LocalTextToolbar.current
    val uriHandler = LocalUriHandler.current
    // Soft keyboard controller: shown explicitly on touch since requestFocus() on an already-focused
    // hidden field is a no-op (focus remains after hiding, so the keyboard would not reappear).
    val keyboard = LocalSoftwareKeyboardController.current
    // Mouse click counting for double (word) / triple (line) selection: tracks time and position of
    // the previous click; a repeat in the same cell within the threshold increments the count.
    // Keyed on state so the counter resets on tab switch; otherwise the first click on a new tab at
    // the same position within the threshold would be miscounted as a double/triple click.
    var clickCount by remember(state) { mutableStateOf(0) }
    var lastClickMark by remember(state) { mutableStateOf<TimeMark?>(null) }
    var lastClickPos by remember(state) { mutableStateOf<TerminalPos?>(null) }

    return this
        // Mouse wheel: when the app listens for the mouse — send a wheel report; in alt-screen without
        // mouse tracking (less/man) — arrows (3 rows per "tick"), since there's no own scrollback.
        // Intercept in the Initial pass and consume the event so verticalScroll doesn't jog scrollback;
        // otherwise (primary buffer, no reporting) pass it through — the wheel scrolls scrollback normally.
        // metrics in the keys: reportMouseAt computes the cell from geometry captured at loop start —
        // without restarting after a font-size change, coordinates would use the old grid.
        .pointerInput(state, closed, metrics, hover) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type != PointerEventType.Scroll || closed) continue
                    val reporting = state.mouseTracking != MouseTracking.Off
                    if (!reporting && !state.altScreen) continue
                    val change = event.changes.firstOrNull() ?: continue
                    val dy = change.scrollDelta.y
                    if (dy != 0f) {
                        val up = dy < 0f
                        if (reporting) {
                            grid.reportMouseAt(if (up) MouseButton.WheelUp else MouseButton.WheelDown, MouseEventType.Press, change.position.x, change.position.y)
                        } else {
                            val seq = arrowSequence(if (up) ArrowKey.Up else ArrowKey.Down, state.applicationCursorKeys)
                            repeat(3) { state.send(seq) }
                        }
                    }
                    event.changes.forEach { it.consume() }
                }
            }
        }
        // Hover reporting for AnyEvent (DEC 1003): the app wants motion events even with no button
        // held. Send Move only on a cell change (button 3 = "not held" is set inside
        // encodeMouseReport). Motion with a button held is Drag, reported by the gesture loops below
        // (left — awaitEachGesture, middle/right — raw handler), so here we suppress events with any
        // button held, else one motion frame would go out as both Move and Drag.
        .pointerInput(state, closed, metrics, hover) {
            var lastHover: TerminalPos? = null
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (closed || state.mouseTracking != MouseTracking.AnyEvent) continue
                    if (event.type != PointerEventType.Move || event.buttons.areAnyPressed) continue
                    val change = event.changes.firstOrNull { !it.pressed } ?: continue
                    val pos = grid.posAt(change.position.x, change.position.y)
                    if (pos != lastHover) {
                        grid.reportMouseAt(MouseButton.Left, MouseEventType.Move, change.position.x, change.position.y)
                        lastHover = pos
                    }
                }
            }
        }
        // Link (hand) cursor on Ctrl+hover: track the hovered cell and whether an openable link sits
        // under it. Independent of mouse-tracking mode — a local UI affordance, nothing is sent to
        // the app. Ctrl press/release is handled in onPreviewKeyEvent using the tracked hover.hoverPos.
        .pointerInput(state, closed, metrics, hover) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    when (event.type) {
                        PointerEventType.Exit -> { hover.hoverPos = null; hover.linkHover = false; hover.hoveredPath = null }
                        PointerEventType.Move, PointerEventType.Enter -> {
                            if (event.buttons.areAnyPressed) { hover.linkHover = false; hover.hoveredPath = null; continue }
                            val change = event.changes.firstOrNull() ?: continue
                            val pos = grid.posAt(change.position.x, change.position.y)
                            hover.hoverPos = pos
                            hover.updateHoverAffordance(pos, event.keyboardModifiers.isCtrlPressed)
                        }
                        else -> {}
                    }
                }
            }
        }
        .pointerHoverIcon(if (hover.linkHover) PointerIcon.Hand else PointerIcon.Default)
        // Middle/right mouse buttons: awaitFirstDown (in the gesture below) reacts only to the primary
        // (left) button, so middle/right clicks are caught here on raw events. With active mouse
        // tracking — report press/release to the app; otherwise middle = paste (X11 PRIMARY selection
        // with a clipboard fallback), right = copy the current selection to the clipboard.
        .pointerInput(state, closed, metrics, hover) {
            var reported: MouseButton? = null
            var lastPos: TerminalPos? = null
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                    if (closed) continue
                    val mods = event.keyboardModifiers
                    val shift = mods.isShiftPressed
                    val reporting = state.mouseTracking != MouseTracking.Off && !shift
                    val x = change.position.x
                    val y = change.position.y
                    val pos = grid.posAt(x, y)
                    when (event.type) {
                        PointerEventType.Press -> {
                            val btn = when {
                                event.buttons.isTertiaryPressed -> MouseButton.Middle
                                event.buttons.isSecondaryPressed -> MouseButton.Right
                                else -> null
                            } ?: continue
                            if (reporting) {
                                grid.reportMouseAt(btn, MouseEventType.Press, x, y, shift, mods.isAltPressed, mods.isCtrlPressed)
                                reported = btn
                                lastPos = pos
                            } else if (btn == MouseButton.Middle) {
                                // Middle click = PRIMARY paste (PRIMARY → in-app buffer → CLIPBOARD).
                                // Reading PRIMARY on Wayland is a subprocess, so the whole flow is async.
                                pastePrimaryOrClipboard()
                            } else {
                                // Right click = copy the current selection to the clipboard (no paste —
                                // paste stayed on the middle button). No-op if nothing is selected. The
                                // selection isn't cleared so it can be copied again.
                                copySelection()
                            }
                            change.consume()
                        }
                        // Middle/right button drag (DEC 1002/1003): awaitFirstDown in the gesture below
                        // reacts only to the primary button, so motion with middle/right held is tracked
                        // here — report only on a cell change to avoid spamming.
                        PointerEventType.Move -> reported?.let { btn ->
                            // If the app disabled tracking (or Shift is held) mid-drag — stop reporting,
                            // but still consume the event until the button is released.
                            if (reporting && pos != lastPos) {
                                grid.reportMouseAt(btn, MouseEventType.Drag, x, y, shift, mods.isAltPressed, mods.isCtrlPressed)
                                lastPos = pos
                            }
                            change.consume()
                        }
                        PointerEventType.Release -> reported?.let { btn ->
                            if (reporting) {
                                grid.reportMouseAt(btn, MouseEventType.Release, x, y, shift, mods.isAltPressed, mods.isCtrlPressed)
                            }
                            reported = null
                            lastPos = null
                            change.consume()
                        }
                        else -> {}
                    }
                }
            }
        }
        .pointerInput(state, metrics, hover, funnelAvailable, touchInput) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                textToolbar.hide()
                if (down.type == PointerType.Mouse) {
                    // This handler restarts when the funnel mounts or unmounts: a click after
                    // Find opens or the session closes must focus the grid, rather than request
                    // focus through the field's detached requester.
                    if (funnelAvailable && !isSoftKeyboardPlatform) imeFocusRequester.requestFocus()
                    else focusRequester.requestFocus()
                    val mods = currentEvent.keyboardModifiers
                    val shift = mods.isShiftPressed
                    // Left button with mouse tracking held: translate press/drag/release into reports
                    // until released. (Middle/right are caught by the separate handler below —
                    // awaitFirstDown reacts only to the primary button.) Shift forces selection.
                    if (state.mouseTracking != MouseTracking.Off && !shift) {
                        val ctrl = mods.isCtrlPressed
                        val alt = mods.isAltPressed
                        grid.reportMouseAt(MouseButton.Left, MouseEventType.Press, down.position.x, down.position.y, shift, alt, ctrl)
                        down.consume()
                        var last = grid.posAt(down.position.x, down.position.y)
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                ?: continue
                            if (change.pressed) {
                                val pos = grid.posAt(change.position.x, change.position.y)
                                if (pos != last) {
                                    // In Normal mode (1000) drag isn't reported — encodeMouseReport
                                    // returns false and sends nothing; for 1002/1003 a report goes out.
                                    grid.reportMouseAt(MouseButton.Left, MouseEventType.Drag, change.position.x, change.position.y, shift, alt, ctrl)
                                    last = pos
                                }
                                change.consume()
                            } else {
                                grid.reportMouseAt(MouseButton.Left, MouseEventType.Release, change.position.x, change.position.y, shift, alt, ctrl)
                                change.consume()
                                break
                            }
                        }
                        return@awaitEachGesture
                    }
                    // Local selection. Click counter: 1 — drag selection, 2 — word, 3 — row.
                    val pos = grid.posAt(down.position.x, down.position.y)
                    // Ctrl+click on a link — open the URI (don't start a selection). An OSC 8
                    // hyperlink wins; otherwise fall back to a bare http(s)/ftp URL detected in the
                    // row text. The URI comes from an untrusted server — open only safe web schemes,
                    // blocking file:/javascript:/anything else that could harm locally.
                    if (mods.isCtrlPressed) {
                        val uri = openableLinkAt(state.screen, pos.row, pos.col)
                        if (uri != null) {
                            runCatching { uriHandler.openUri(uri) }
                            down.consume()
                            return@awaitEachGesture
                        }
                        // No URL here: a file path (bare, or a file:// link) opens in this
                        // session's file panel. The path is server-controlled text, so it goes to
                        // the SFTP pane (which only ever lists it), never to the platform URI handler.
                        val path = hover.filePathUnderPos(pos)
                        val open = onOpenPath
                                if (path != null && open != null) {
                            open(path.uri)
                            down.consume()
                            return@awaitEachGesture
                        }
                    }
                    val multi = lastClickPos == pos &&
                        lastClickMark?.let { it.elapsedNow() < DOUBLE_CLICK_MS.milliseconds } == true
                    clickCount = if (multi) clickCount + 1 else 1
                    lastClickMark = TimeSource.Monotonic.markNow()
                    lastClickPos = pos
                    when ((clickCount - 1) % 3) {
                        1 -> state.selectWordAt(pos)   // double click — word
                        2 -> state.selectLineAt(pos)   // triple click — row
                        else -> {                       // single — drag selection
                            state.beginSelection(pos)
                            val dragged = drag(down.id) { change ->
                                change.consume()
                                state.extendSelection(grid.posAt(change.position.x, change.position.y))
                            }
                            if (!dragged || state.selection?.isEmpty != false) state.clearSelection()
                        }
                    }
                    // A finished mouse selection becomes PRIMARY — the source for a middle click.
                    publishPrimary()
                } else {
                    // Touch: first — did the finger land on a handle of an existing selection? If so,
                    // drag that edge (hold the other) — edge adjustment like in messengers; update the
                    // "Copy" menu when done. Handle anchors and down.position are in the same content
                    // coordinate system (pointerInput is after verticalScroll/padding), so compare directly.
                    val sel = state.selection
                    val handle = sel?.let { hitTestSelectionHandle(down.position, it, metrics, handleTouchRadiusPx) }
                    if (handle != null) {
                        drag(down.id) { change ->
                            change.consume()
                            val pos = grid.posAt(change.position.x, change.position.y)
                            if (handle == SelectionHandle.START) state.moveSelectionStart(pos)
                            else state.moveSelectionEnd(pos)
                        }
                        if (state.selection?.isEmpty != false) state.clearSelection() else { showCopyMenu(); publishPrimary() }
                        return@awaitEachGesture
                    }
                    // Otherwise split the gestures so tap-for-keyboard and long-press-for-selection
                    // don't fight. Long press → selection mode (don't raise the keyboard); a short tap
                    // → keyboard; finger movement goes to scrolling.
                    val held = awaitLongPressOrCancellation(down.id)
                    if (held != null) {
                        // On hold, immediately select the word under the finger (like in messengers) —
                        // selection and handles show instantly, no need to move the finger. A further
                        // drag extends the edge from the word; raise the "Copy" menu at the end.
                        state.selectWordAt(grid.posAt(held.position.x, held.position.y))
                        drag(held.id) { change ->
                            change.consume()
                            state.extendSelection(grid.posAt(change.position.x, change.position.y))
                        }
                        if (state.selection?.isEmpty != false) state.clearSelection() else { showCopyMenu(); publishPrimary() }
                    } else if (touchInput && funnelAvailable) {
                        // Not a long press: if the finger is already released — it's a tap, raise the
                        // keyboard; if still on screen (scrolling took the gesture) — leave it.
                        val released = currentEvent.changes.none { it.id == down.id && it.pressed }
                        if (released) {
                            imeFocusRequester.requestFocus()
                            keyboard?.show()
                        }
                    }
                }
            }
        }
}
