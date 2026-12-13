package app.skerry.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.skerry.shared.ssh.PtySize
import app.skerry.shared.terminal.TermCell
import app.skerry.shared.terminal.TerminalState
import app.skerry.ui.app.LocalUserActivity
import app.skerry.ui.design.ClaimKeyboard
import app.skerry.ui.design.ImeFunnelField
import app.skerry.ui.design.StatusAnnouncer
import app.skerry.ui.design.sanitizeServerText
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.failed_command_action
import app.skerry.ui.generated.resources.term_copy_failed
import app.skerry.ui.generated.resources.term_copy_selection
import app.skerry.ui.generated.resources.term_copy_succeeded
import app.skerry.ui.generated.resources.term_input_rejected
import app.skerry.ui.generated.resources.term_jump_announced
import app.skerry.ui.generated.resources.term_jump_announced_exit
import app.skerry.ui.generated.resources.term_jump_none
import app.skerry.ui.generated.resources.term_keyboard_input
import app.skerry.ui.generated.resources.term_mark_select_next
import app.skerry.ui.generated.resources.term_mark_select_prev
import app.skerry.ui.generated.resources.term_open_path_in_files
import app.skerry.ui.generated.resources.term_output_accessibility_label
import app.skerry.ui.generated.resources.term_read_next_selected_text
import app.skerry.ui.generated.resources.term_read_selected_text_from_start
import app.skerry.ui.generated.resources.term_select_last_output_line
import app.skerry.ui.generated.resources.term_select_line_at_cursor
import app.skerry.ui.generated.resources.term_select_previous_output_line
import app.skerry.ui.generated.resources.term_select_word_at_cursor
import app.skerry.ui.generated.resources.term_selected_text
import app.skerry.ui.generated.resources.term_selected_text_end
import app.skerry.ui.generated.resources.term_selected_text_more
import app.skerry.ui.generated.resources.term_sudo_offer
import app.skerry.ui.generated.resources.terminal_reverse_search_no_matches
import app.skerry.ui.generated.resources.terminal_reverse_search_prompt
import app.skerry.ui.theme.Skerry
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

// Test-only counter of TerminalScreen body executions (single-threaded: composition or the
// sequential test JVM; revisit before enabling parallel test execution). Pins that the cursor
// blink repaints its overlay without recomposing the screen.
internal var terminalScreenCompositions = 0

internal const val PADDING_DP = 14
// Longest command text the jump announcement quotes — a screen reader reads it aloud whole.
private const val MAX_JUMP_ANNOUNCE_CHARS = 80
// Number of history matches shown at once in the reverse-search (Ctrl-R) overlay.
private const val REVERSE_SEARCH_ROWS = 6

/**
 * One consistent settled-screen read for the auto-fit machine (see the convergence effect in
 * [TerminalScreen]). [version] sits first so the equality snapshotFlow dedupes on short-circuits
 * before ever comparing the row list.
 */
private data class AutoFitScreenRead(
    val version: Int,
    val cols: Int,
    val screen: List<List<TermCell>>,
    val rows: Int,
    val cursorRow: Int,
)

@Composable
fun TerminalScreen(
    state: TerminalScreenState,
    modifier: Modifier = Modifier,
    imeInput: Boolean = false,
    imeTransform: ((String) -> String)? = null,
    fixedGrid: PtySize? = null,
    // Auto-shrink the font while wide output soft-wraps (issue #180, mobile: a narrow screen turns
    // wide output into a wall of wrapped lines). The state machine lives on
    // [TerminalScreenState.autoFit]; desktop keeps the user's font size. Ignored with a pinned
    // grid, whose font is scaled to the recording's geometry instead.
    autoFitEnabled: Boolean = false,
    // Whether this is the pane the user is typing into. On a split every pane draws its own
    // terminal, and only the focused one claims the keyboard — otherwise the last one composed
    // would take it and the accent border would point at a pane that receives nothing.
    focused: Boolean = true,
    /**
     * Drawn just under the cursor, in the terminal's own coordinates — the sharing hint ("… is
     * typing") belongs at the place where the text is appearing, and only this composable knows
     * where that is. Receives a [Modifier] carrying the offset; `null` draws nothing.
     */
    cursorOverlay: (@Composable (Modifier) -> Unit)? = null,
    // Ctrl+click on a file path in the output hands it here (the caller reveals it in its session's
    // file panel). `null` — no path affordance at all: the setting is off, or this pane has no file
    // panel of its own (split pane, recording playback, preview).
    onOpenPath: ((String) -> Unit)? = null,
    onExplainFailedCommand: ((app.skerry.shared.terminal.ShellCommandMark?) -> Unit)? = null,
) {
    terminalScreenCompositions++
    DisposableEffect(state) {
        state.attachRenderer()
        onDispose { state.detachRenderer() }
    }
    // Terminal font/size from Appearance settings ([LocalTerminalAppearance]); defaults to Hack 13px
    // where no provider is set (mobile target/preview/connection screen). Ligatures always disabled
    // ([NO_LIGATURES]) so `->`/`=>`/`!=` never merge regardless of font.
    val appearance = LocalTerminalAppearance.current
    // Terminal color theme (Appearance settings): background/text/ANSI/cursor accent. Read live by
    // Box background, textStyle, cellBgColor, cursor, and selection below.
    val termTheme = LocalTerminalTheme.current
    val mono = rememberTerminalFontFamily(appearance.font)
    val density = LocalDensity.current
    // Soft-keyboard input is invisible to the vault gate's own input modifier — reported here.
    val userActivity = LocalUserActivity.current
    // A full TUI screen redraws hundreds of distinct glyph runs per frame; the default layout cache
    // (8 entries) thrashes and re-lays-out every run every frame. Sized to hold a busy screen's runs.
    // Color is passed at draw time (see drawGlyphText), so cache hits stay theme-safe.
    val measurer = rememberTextMeasurer(cacheSize = 1024)
    val paddingPx = with(density) { PADDING_DP.dp.toPx() }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    // Keyed on appearance itself (@Immutable data class, structural equality): changes exactly when
    // font/size changes. FontFamily is not a reliable key — equality of two built instances depends
    // on compose-resources Font.equals, so reference-equality would invalidate textStyle/metrics on
    // every recomposition. mono is captured by the lambda and stays consistent with appearance.font.
    val baseStyle = remember(appearance, termTheme) {
        TextStyle(
            fontFamily = mono,
            fontFeatureSettings = NO_LIGATURES,
            fontSize = appearance.fontSizeSp.sp,
            lineHeight = (appearance.fontSizeSp * appearance.lineHeight).sp,
            // Letter spacing is part of advance: cellWidth below is measured with this same style, so
            // the grid (glyphs/background/cursor/mouse) stays consistent for any value.
            letterSpacing = appearance.letterSpacingSp.sp,
            color = termTheme.foreground,
        )
    }
    // With a pinned grid ([fixedGrid]) the font is scaled so that grid fills the viewport; the scale
    // is derived from metrics measured at the unscaled size, so the style has to be built twice.
    val baseMetrics = remember(baseStyle, density) { terminalMetrics(measurer, baseStyle, density) }
    val autoFitOn = autoFitEnabled && fixedGrid == null
    val fontScale = when {
        fixedGrid != null -> fitFontScale(
            viewportSize.width.toFloat(), viewportSize.height.toFloat(), paddingPx, baseMetrics,
            fixedGrid.cols, fixedGrid.rows,
        )
        autoFitOn -> state.autoFit.scale
        else -> 1f
    }
    // While auto-shrunk the row gap tightens toward the glyph height ([AUTOFIT_LINE_HEIGHT_RATIO]):
    // the user's own line-height ratio is tuned for a reading size and leaves visually huge gaps at
    // 7-8px. Restored together with the font size.
    val autoFitShrunk = autoFitOn && fontScale < 1f
    val textStyle = remember(baseStyle, fontScale, autoFitShrunk) {
        if (fontScale == 1f) {
            baseStyle
        } else {
            baseStyle.copy(
                fontSize = baseStyle.fontSize * fontScale,
                lineHeight = if (autoFitShrunk) {
                    baseStyle.fontSize * fontScale * autoFitLineHeightRatio(appearance.lineHeight)
                } else {
                    baseStyle.lineHeight * fontScale
                },
                letterSpacing = baseStyle.letterSpacing * fontScale,
            )
        }
    }
    val sessionState by state.state.collectAsState()
    val closed = sessionState is TerminalState.Closed
    val scroll = rememberScrollState()
    val focusRequester = remember { FocusRequester() }
    // Hidden IME field (touch input): holds focus/keyboard, always reset to the anchor.
    val imeFocusRequester = remember { FocusRequester() }
    // System clipboard, the platform's own path where it has one ([SystemClipboard]); reads/writes
    // go through clipboardScope (called fire-and-forget from non-suspend key/mouse handlers).
    val clipboard = rememberSystemClipboard()
    val clipboardScope = rememberCoroutineScope()
    val textToolbar = LocalTextToolbar.current
    var layoutCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    // Shell-integration jump strings, resolved once: the announcement template for
    // [jumpToCommand], and the custom accessibility action labels (the screen-reader way to
    // jump + select — no chord exists under TalkBack).
    val jumpAnnounceTemplate = stringResource(Res.string.term_jump_announced)
    val jumpAnnounceExitTemplate = stringResource(Res.string.term_jump_announced_exit)
    val jumpNoneText = stringResource(Res.string.term_jump_none)
    val selectPrevLabel = stringResource(Res.string.term_mark_select_prev)
    val selectNextLabel = stringResource(Res.string.term_mark_select_next)
    val explainFailedLabel = stringResource(app.skerry.ui.generated.resources.Res.string.failed_command_action)
    val selectWordLabel = stringResource(Res.string.term_select_word_at_cursor)
    val selectLineLabel = stringResource(Res.string.term_select_line_at_cursor)
    val selectLastOutputLabel = stringResource(Res.string.term_select_last_output_line)
    val selectPreviousOutputLabel = stringResource(Res.string.term_select_previous_output_line)
    val readNextSelectionLabel = stringResource(Res.string.term_read_next_selected_text)
    val readSelectionFromStartLabel = stringResource(Res.string.term_read_selected_text_from_start)
    val terminalOutputLabel = stringResource(Res.string.term_output_accessibility_label)
    val copySelectionLabel = stringResource(Res.string.term_copy_selection)
    val openPathLabel = stringResource(Res.string.term_open_path_in_files)
    var speechOffset by remember(state, state.selection) { mutableStateOf(0) }
    var speechPart by remember(state, state.selection) { mutableStateOf(1) }
    val selectedChunk = remember(state, state.selection, state.screenContentVersion, speechOffset) {
        state.selectedSpeechChunk(speechOffset)
    }
    val nextSpeechOffset = selectedChunk?.nextOffset
    val selectedPath = remember(state, state.selection, state.screenContentVersion, onOpenPath) {
        if (onOpenPath == null) null else state.selectedPath()
    }
    val selectedTextAnnouncement = selectedChunk?.let { chunk ->
        val spoken = sanitizeServerText(chunk.text, 160, allowNewlines = true)
        when {
            chunk.nextOffset != null -> stringResource(Res.string.term_selected_text_more, speechPart, spoken)
            speechPart > 1 -> stringResource(Res.string.term_selected_text_end, speechPart, spoken)
            else -> stringResource(Res.string.term_selected_text, spoken)
        }
    }
    var terminalAnnouncement by remember(state) { mutableStateOf("") }
    var copyFailureCount by remember(state) { mutableStateOf(0) }
    var copySuccess by remember(state) { mutableStateOf(false) }
    val copyFailureAnnouncement = if (copyFailureCount > 0) {
        stringResource(Res.string.term_copy_failed, copyFailureCount)
    } else ""

    // Bumped every time a selection is actually copied to the clipboard (right click / Ctrl+Shift+C /
    // touch "Copy" menu) — drives the transient "Copied" banner overlay below. Starts at 0 (no banner
    // on first composition); each increment re-triggers the banner's show-then-hide timer.
    var copiedNonce by remember(state) { mutableStateOf(0) }
    val copySuccessAnnouncement = if (copySuccess) {
        stringResource(Res.string.term_copy_succeeded, copiedNonce)
    } else ""

    // Monospace cell size in pixels is the single source of truth for geometry: glyphs, background,
    // selection, cursor, mouse, and handles are all derived from it via col*cellWidth /
    // row*cellHeight, so everything stays consistent across fonts and system scale.
    val metrics = remember(textStyle, density) { terminalMetrics(measurer, textStyle, density) }
    val hover = remember(state, metrics, onOpenPath != null) { TerminalHover(state, onOpenPath != null) }

    // Who may type here, for [ClaimKeyboard] — which owns the rest of the rules (modals, the
    // window, chrome handing the keyboard back). Touch is excluded on purpose: on [imeInput] the
    // hidden field would raise the soft keyboard on connect and push the layout up, so the phone
    // waits for a tap. The find bar owns the keyboard while it is open, and only the focused pane
    // of a split may hold it — that is how the keyboard follows the ⌘/Ctrl+Shift+arrow chord.
    val searchOpen = state.search.query != null
    val funnelAvailable = imeInput && !closed && !searchOpen
    // The mobile-only chrome branches (tap-to-type, selection handles, phone find-bar layout) key
    // on this, not on [imeInput]: the desktop now runs the same funnel path without growing the
    // phone's touch chrome.
    val touchInput = imeInput && isSoftKeyboardPlatform
    // [hasFocus] is what keeps the claim from taking the keyboard off a sibling that owns it — the
    // assistant's ask field and the sidebar's filter are no one's modal.
    val hasFocus = remember(state) { mutableStateOf(false) }
    // Desktop: the claim retargets to the funnel field (the IME owns text input there), so the
    // claimable node is the invisible field instead of the pane. Touch keeps the pane as the
    // claimed node and stays disabled on the IME path — the phone waits for a tap.
    val claimFocus = if (imeInput && !isSoftKeyboardPlatform) imeFocusRequester else focusRequester
    val claimEnabled = if (isSoftKeyboardPlatform) focused && !closed && !imeInput && !searchOpen
    else focused && !closed && !searchOpen
    ClaimKeyboard(
        claimFocus,
        state,
        focused = hasFocus,
        enabled = claimEnabled,
    )

    // Color queries (OSC 10/11/12, OSC 4) are answered with the theme this pane is drawn in.
    LaunchedEffect(state, termTheme) { state.applyTerminalTheme(termTheme) }

    // Autoscroll to bottom on new output — but only when the user was already at the bottom
    // (sticky bottom, like a real terminal): scrolling up to read history must survive streaming
    // output instead of being yanked back down on every chunk. Typing/pasting (inputVersion) always
    // snaps back to the live screen (xterm's scroll-on-keypress). Watches both snapshotVersion and
    // scroll.maxValue: layout recomputes content height in the placement phase, after the snapshot,
    // so reading maxValue at snapshot time would be stale. This matters especially on `clear`, where
    // height changes sharply: scrolling by the old maxValue lands past the new bottom (stale text
    // still visible) or into empty space. snapshotFlow re-emits once the value is recomputed, so
    // this always lands on the actual bottom (or top, if content shrank).
    LaunchedEffect(state, metrics) {
        // "At the bottom" tolerance: a couple of rows, absorbing the sub-row slack below the grid.
        val autoScroll = TerminalAutoScroll(state.inputVersion, slackPx = (2 * metrics.cellHeight).roundToInt())
        snapshotFlow { Triple(state.snapshotVersion, state.inputVersion, scroll.maxValue) }
            .collect { (_, input, max) ->
                val snap = autoScroll.shouldSnap(scroll.value, max, input)
                // While a search hit is selected, the viewport belongs to the search: output
                // streaming in must not yank the user away from the line they are reading.
                // shouldSnap is still consulted (it tracks input/max) — only the scroll is skipped.
                if (snap && state.search.currentMatch == null) scroll.scrollTo(max)
            }
    }

    // Bring the selected search hit into view (only when it is off-screen — see scrollToRow), so
    // stepping through matches moves the viewport the way a browser's find bar does. Keyed on the
    // user's own navigation (searchNavVersion) plus the selected index, never on the match's row:
    // while scrollback evicts rows under streaming output, that row shifts on its own, and
    // following it would drag the viewport away from what the user is reading.
    LaunchedEffect(state, metrics, paddingPx) {
        var lastSelection: Pair<Int, Int>? = null
        snapshotFlow { Triple(state.search.navVersion, state.search.index, viewportSize.height) }
            .collect { (navVersion, index, height) ->
                val match = state.search.currentMatch
                if (match == null || height == 0) return@collect
                val selection = navVersion to index
                if (selection == lastSelection) return@collect
                lastSelection = selection
                val target = scrollToRow(
                    row = match.row,
                    currentScroll = scroll.value,
                    viewportPx = (height - 2 * paddingPx).coerceAtLeast(metrics.cellHeight),
                    maxScroll = scroll.maxValue,
                    cellHeight = metrics.cellHeight,
                )
                if (target != null) scroll.scrollTo(target)
            }
    }

    // OSC 52: the app (tmux/vim) requests writing text to the system clipboard; done on the UI thread.
    // Emissions arrive only when the clipboard-write gate is on (default off, enforced in the
    // emulator); the emulator never forwards server clipboard-read requests, so no user clipboard leak.
    LaunchedEffect(state) {
        // try/catch per write: one failed copy (clipboard unavailable) must not kill collect, or OSC
        // 52 would stop working for the rest of the session. Coroutine cancellation is rethrown.
        state.clipboardCopies.collect {
            try {
                clipboard.write(it)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Clipboard unavailable/busy: drop the copy silently, collect keeps running.
            }
        }
    }

    // Viewport size in cells is pushed to the PTY/emulator on first layout and on window resize;
    // without this the grid stays at the default 80x24 and wide output wraps. state.resize dedupes on
    // its own. Measured on the outer Box (viewport), not the scrollable Text, whose size is the full
    // content height. ([paddingPx]/[viewportSize] are declared above — the font scale needs them.)
    // Glyphs/cursor stay hidden until the grid has been fitted to the viewport at least once: otherwise
    // the shell's first output would land on the default 80x24 and then "re-flow" on resize — a visible
    // jump on open. Until then only the terminal background is visible, then the final layout appears.
    var sized by remember(state) { mutableStateOf(false) }
    // state MUST be a key: switching tabs only changes state (a new TerminalScreenState for the active
    // session), while viewportSize/metrics/paddingPx stay the same. sized resets to false (remember(state)
    // above), and without the state key this effect wouldn't restart — resize wouldn't fire, sized would
    // stay false forever, and the grid/cursor wouldn't render (output "disappears" when switching tabs).
    LaunchedEffect(state, viewportSize, metrics, paddingPx) {
        if (viewportSize.width == 0 || viewportSize.height == 0) return@LaunchedEffect
        // Resize debounce: during the soft-keyboard animation (adjustResize) the viewport changes every
        // frame; without a delay the PTY would resize on every intermediate size, re-flowing the grid and
        // making the text "flicker/jump and settle back". A new resize restarts the effect and cancels the
        // pending one, so this fires once the size has settled. The very first resize (sized=false, terminal
        // opening) happens instantly, without a delay.
        if (sized) delay(150)
        // With a pinned grid the emulator keeps the recording's geometry (the font was scaled to it
        // instead); only the content pixel size follows the viewport.
        val content = gridSizeFor(viewportSize.width.toFloat(), viewportSize.height.toFloat(), paddingPx, metrics)
        state.resize(if (fixedGrid == null) content else fixedGrid.copy(widthPx = content.widthPx, heightPx = content.heightPx))
        sized = true
    }

    // Auto-fit convergence (issue #180): one machine step per *settled* snapshot — one whose grid
    // width matches what the current metrics imply. Right after a step the emulator still holds the
    // previous, narrower grid with its old wrap flags; stepping again on it would run far past the
    // fit, so snapshots are skipped until the resize above (debounce included) has landed. Each
    // step shrinks the font -> metrics change -> the resize effect reflows the grid -> the next
    // settled snapshot drives the next step, until the output fits or the floor is reached.
    if (autoFitOn) {
        val autoFitFloorScale = autoFitFloor(appearance.fontSizeSp)
        LaunchedEffect(state, viewportSize, metrics, paddingPx, autoFitFloorScale) {
            if (viewportSize.width == 0 || viewportSize.height == 0) return@LaunchedEffect
            val expectedCols =
                gridSizeFor(viewportSize.width.toFloat(), viewportSize.height.toFloat(), paddingPx, metrics).cols
            // All four values are read inside snapshotFlow so they come from one consistent
            // snapshot: publishes are individual writes from the session scope, and piecemeal
            // reads in the collect body could pair a fresh screen with a stale cursor — counting
            // the user's own wrapped command line as wide output and taking a spurious step.
            // One scale-moving step per effect instance: after a step the grid keeps its old
            // column count until recomposition rebuilds metrics and restarts this effect, so
            // snapshots streaming in during that gap still pass the cols gate with stale wrap
            // flags — stepping on them would run past the fit. A step that did not move the
            // scale (already at the floor, Overshot -> Converged) restarts nothing and must
            // not latch, or the machine would freeze there.
            var stepped = false
            snapshotFlow {
                AutoFitScreenRead(state.snapshotVersion, state.cols, state.screen, state.rows, state.cursorRow)
            }.collect { read ->
                if (stepped) return@collect
                // Nothing left to decide once the machine is done or handed over — skip the scan,
                // not just the step: this collector outlives convergence by the whole session.
                if (state.autoFit.converged || state.autoFit.locked) return@collect
                // A dead session cannot reflow (its command queue closed with the output), so a
                // step here would only rescale the frozen glyphs without re-wrapping them —
                // exactly what the Disconnected screen declines to offer manually.
                if (state.state.value is TerminalState.Closed) return@collect
                if (read.cols != expectedCols) return@collect
                val before = state.autoFit.scale
                state.autoFit.onScreenSettled(
                    wrapped = gridNeedsShrink(read.screen, read.rows, read.cursorRow),
                    floor = autoFitFloorScale,
                )
                if (state.autoFit.scale != before) stepped = true
            }
        }
    }

    // A single state snapshot per recomposition: both the text overlay and the cursor overlay read the
    // same screen/cursor — otherwise the snapshot could diverge between the two draw passes (cursor at a
    // new position on the old grid). Compose repaints both on the next publish (snapshotVersion).
    val screen = state.screen

    // Bottom scroll slack: a grid of rows rows is shorter than the viewport by the remainder of its
    // height divided by a row (floor in gridSizeFor). Without compensation, scrolling down lets the last
    // scrollback row peek into this gap from the top — after `clear`, the very command row that should
    // scroll up. Add an empty gap below the content: then maxValue == scrollback height and the live grid
    // sticks to the viewport top (history hides upward, like a real terminal).
    val bottomSlack = with(density) {
        (viewportSize.height - 2 * paddingPx - state.rows * metrics.cellHeight).coerceAtLeast(0f).toDp()
    }

    // The scrollable content height is set explicitly in pixels (row count × cellHeight), not by an
    // invisible Text's row count: the actual Text row height across platforms (Compose/Skia on desktop
    // vs Android) may differ from the cellHeight the Canvas draws with. On long scrollback the drift
    // accumulates and skews maxValue by ~a row — then scrolling down under-scrolls and a scrollback row
    // peeks from the top (after `clear` — the command row). This way we don't depend on font metrics.
    val contentHeight = with(density) { (screen.size * metrics.cellHeight).toDp() }
    // The Text underlay itself is invisible: it sets the input/IME area and focus — glyphs are drawn by a separate overlay (below).
    val structural = remember { AnnotatedString("") }

    val structuralStyle = remember(textStyle) { textStyle.copy(color = Color.Transparent) }

    // try/catch per clipboard coroutine: the scope from rememberCoroutineScope carries a regular Job (not
    // a Supervisor), so an unhandled exception in one operation would cancel the whole scope and kill
    // copy/paste for the rest of the session. Rethrow cancellation and announce clipboard failures.
    fun copySelection(): Boolean {
        val text = state.selectedCopyText() ?: return false
        clipboardScope.launch {
            try {
                clipboard.write(text)
                // The banner comes after the write, not before it: where the platform's own clipboard
                // owns the buffer there is no second one to fall back to, so a refused copy leaves
                // nothing behind and "Copied" over an unchanged clipboard would be a lie (#282).
                copiedNonce++
                copyFailureCount = 0
                copySuccess = true
                terminalAnnouncement = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                copyFailureCount++
                copySuccess = false
                terminalAnnouncement = ""
            }
        }
        return true
    }

    // System CLIPBOARD text; which clipboard that is belongs to [SystemClipboard], shared with the
    // snippet variable dialog (see ClipboardText.kt).
    suspend fun fetchClipboardText(): String? = clipboard.read()

    // Paste from the system clipboard: read asynchronously and send text to the PTY (paste wraps
    // bracketed-paste itself if the app enabled it). Empty/non-text clipboard — no-op.
    fun pasteFromClipboard() {
        clipboardScope.launch {
            try {
                fetchClipboardText()?.let { state.paste(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    // Middle click = PRIMARY paste: system PRIMARY (X11 AWT / Wayland wl-paste, sees selections in other
    // windows) → in-app buffer → CLIPBOARD. Reading PRIMARY on Wayland is a subprocess, so the whole flow
    // goes into a coroutine (Default for reading, paste back on the UI) to not block the click.
    fun pastePrimaryOrClipboard() {
        clipboardScope.launch {
            try {
                val primary = withContext(Dispatchers.Default) { readPrimarySelectionText() }
                    ?.takeUnless { it.isBlank() }
                    ?: state.primarySelection?.takeUnless { it.isBlank() }
                if (primary != null) state.paste(primary) else fetchClipboardText()?.let { state.paste(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    // Publish a finished mouse selection as PRIMARY: to system PRIMARY (X11 AWT / Wayland wl-copy) and
    // the in-app buffer. Then middle click pastes exactly what was selected. Writing PRIMARY on Wayland
    // is a subprocess, so it goes into a coroutine (Default) to not block the UI. No-op if nothing is selected.
    fun publishPrimary() {
        val text = state.capturePrimarySelection() ?: return
        clipboardScope.launch {
            try {
                withContext(Dispatchers.Default) { writePrimarySelectionText(text) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    // System text "Copy" menu over the selection — a touch copy affordance (Ctrl+Shift+C on a mouse).
    fun showCopyMenu() {
        val sel = state.selection ?: return
        if (state.selectedText() == null) return
        val coords = layoutCoords ?: return
        if (!coords.isAttached) return
        val local = selectionAnchorRect(sel, metrics)
        val topLeft = coords.localToWindow(Offset(local.left, local.top))
        val bottomRight = coords.localToWindow(Offset(local.right, local.bottom))
        textToolbar.showMenu(
            rect = Rect(topLeft, bottomRight),
            onCopyRequested = {
                copySelection()
                state.clearSelection()
                textToolbar.hide()
            },
        )
    }

    // Jump to the previous/next command mark (OSC 133), select its output, and say what was
    // landed on — the Ctrl+Shift+Z/X chord and the terminal node's custom accessibility actions
    // (the screen-reader path; no keyboard chord exists under TalkBack) both land here. False
    // when there is no mark in that direction; the chord still consumes the key (see below).
    fun jumpToCommand(forward: Boolean): Boolean {
        val topRow = (scroll.value / metrics.cellHeight).toInt()
        val target = (if (forward) state.commandMarkAfter(topRow) else state.commandMarkBefore(topRow))
            ?: return false
        state.selectCommandOutput(target)
        clipboardScope.launch { scroll.scrollTo((target.promptRow * metrics.cellHeight).toInt()) }
        // The jump's target, announced: the scroll itself is invisible to a screen reader. The
        // exit code rides along when the shell reported one — a silently failing command is the
        // one a jump is most often about.
        val command = state.screen.getOrNull(target.promptRow)
            ?.joinToString("") { it.text }?.trim()?.take(MAX_JUMP_ANNOUNCE_CHARS).orEmpty()
            .ifEmpty { "?" }
        copyFailureCount = 0
        copySuccess = false
        terminalAnnouncement = when (val exit = target.exitCode) {
            null -> jumpAnnounceTemplate.replace("%1\$s", command)
            else -> jumpAnnounceExitTemplate.replace("%1\$s", command).replace("%2\$s", exit.toString())
        }
        return true
    }

    Box(modifier.onSizeChanged { viewportSize = it }.background(termTheme.background)) {
      if (sized && screen.isNotEmpty()) {
          TerminalViewport(state, screen, metrics, scroll, viewportSize, textStyle, measurer, hover.hoveredPath)
      }
      // Keyboard focus sits on this wrapper rather than on the scrolling text inside it: a focusable
      // node within its own verticalScroll makes Compose scroll that container to "reveal" the node
      // when it takes focus, and clicking the pane back into focus slid the whole screen up by a
      // couple of rows. Nothing scrollable wraps this Box, so taking focus moves nothing.
      // Single definition the focus report and the typed-copy guard below both read: the funnel is
      // composed on the desktop IME path while the session is live and the find bar is closed.
      val funnelComposed = funnelAvailable && !isSoftKeyboardPlatform
      Box(
          Modifier
              .fillMaxSize()
              .focusRequester(focusRequester)
              // Screen-reader path for the command-mark jumps (SC 2.1.1): the gutter is a pointer
              // surface and the chords need a hardware keyboard, so the terminal node itself
              // carries select-previous/next actions whenever marks are on screen.
              .semantics {
                  contentDescription = terminalOutputLabel
                  if (selectedTextAnnouncement != null) stateDescription = selectedTextAnnouncement
                  customActions = buildList {
                      if (onExplainFailedCommand != null && !closed && !state.altScreen) {
                          add(CustomAccessibilityAction(explainFailedLabel) { onExplainFailedCommand(state.lastFailedCommand); true })
                      }
                      fun selectAndReset(select: () -> Boolean): Boolean {
                          val selected = select()
                          if (selected) { speechOffset = 0; speechPart = 1 }
                          return selected
                      }
                      add(CustomAccessibilityAction(selectWordLabel) { selectAndReset { state.selectCursorWord() } })
                      add(CustomAccessibilityAction(selectLineLabel) { selectAndReset { state.selectCursorLine() } })
                      add(CustomAccessibilityAction(selectLastOutputLabel) { selectAndReset { state.selectLastOutputLine() } })
                      add(CustomAccessibilityAction(selectPreviousOutputLabel) { selectAndReset { state.selectPreviousOutputLine() } })
                      if (nextSpeechOffset != null) {
                          add(CustomAccessibilityAction(readNextSelectionLabel) {
                              speechOffset = nextSpeechOffset
                              speechPart++
                              true
                          })
                      }
                      if (speechOffset > 0) {
                          add(CustomAccessibilityAction(readSelectionFromStartLabel) {
                              speechOffset = 0
                              speechPart = 1
                              true
                          })
                      }
                      if (state.selection?.isEmpty == false) {
                          add(CustomAccessibilityAction(copySelectionLabel) { copySelection() })
                      }
                      if (onOpenPath != null && selectedPath != null && !closed) {
                          add(CustomAccessibilityAction(openPathLabel) {
                              val currentPath = state.selectedPath()
                              if (currentPath == null) false else { onOpenPath(currentPath); true }
                          })
                      }
                      if (state.commandMarks.isNotEmpty() && !state.altScreen) {
                          // At the end of the jump list the action still speaks.
                          fun jumpOrAnnounceEnd(forward: Boolean): Boolean {
                              if (jumpToCommand(forward)) return true
                              copyFailureCount = 0
                              copySuccess = false
                              terminalAnnouncement = jumpNoneText
                              return false
                          }
                          add(CustomAccessibilityAction(selectPrevLabel) { jumpOrAnnounceEnd(forward = false) })
                          add(CustomAccessibilityAction(selectNextLabel) { jumpOrAnnounceEnd(forward = true) })
                      }
                  }
              }
              // Focus reporting (DEC 1004): vim/tmux get ESC[I/ESC[O on terminal window focus.
              .onFocusChanged {
                  // Touch reports the pane's own focus, byte-for-byte as it shipped. Desktop reads
                  // hasFocus while the funnel (a descendant of this Box) holds the keyboard, so the
                  // claim stays live and the focus report keeps saying "terminal"; with the funnel
                  // absent the pane's own focus decides, as before — the find bar lives outside
                  // this Box and reports its own focus loss the way it always did.
                  val holdsFocus = when {
                      isSoftKeyboardPlatform -> it.isFocused
                      funnelComposed -> it.hasFocus
                      else -> it.isFocused
                  }
                  hasFocus.value = holdsFocus
                  state.notifyFocus(holdsFocus)
              }
              .onPreviewKeyEvent { event ->
                // Toggle the link (hand) cursor as Ctrl is pressed/released without moving the mouse.
                // Runs before the KeyDown guard so a Ctrl KeyUp also clears it. Never consumes the event.
                hover.hoverPos?.let { hover.updateHoverAffordance(it, event.isCtrlPressed) }
                // IME-owned printables are dropped here, at the very top: this is the one place the
                // guard runs for every event shape the platform delivers.
                //
                // Touch: the soft keyboard sends a key event AND the hidden field already feeds the
                // character, so the key copy must not reach the grid a second time.
                //
                // Desktop: AWT re-delivers a printable as a KEY_TYPED event after the KEY_PRESSED
                // copy the grid already sent — Compose maps it to the Unknown type, and foundation's
                // field handler would insert it into the focused funnel (isTypedEvent ignores
                // modifiers), so the shell would receive the character twice (Alt+B arriving as
                // "ESC b b" is the failure mode that motivates this). The copy carries the same
                // modifiers as the press, so consuming only unmodified printables would leak the
                // typed copies of local Ctrl chords on non-Latin-1 layouts (a Russian Ctrl+ч) and
                // still double-send Alt/meta chords; the chords themselves are handled from the
                // KEY_PRESSED above the field, dead keys and lone modifiers never produce a
                // KEY_TYPED, and Cmd on macOS is excluded by AWT — so while the funnel field owns
                // the keyboard, every printable Unknown event is ours to drop. KeyUp carries the
                // character too but never inserts anything, so it still falls through.
                // Split into locals so no single condition exceeds the complexity budget: the
                // desktop branch must stay scoped to Unknown + funnel mounted (the call-site
                // comment above explains the modifier choices).
                val softKeyboardPrintable = isSoftKeyboardEvent(event) &&
                    isImeOwnedPrintable(
                        imeInput,
                        event.isCtrlPressed,
                        event.isAltPressed,
                        event.utf16CodePoint,
                    )
                val desktopTypedPrintable = event.type == KeyEventType.Unknown &&
                    funnelComposed &&
                    isPrintableCodePoint(event.utf16CodePoint)
                if (softKeyboardPrintable || desktopTypedPrintable) {
                    return@onPreviewKeyEvent true
                }
                if (event.type != KeyEventType.KeyDown || closed) return@onPreviewKeyEvent false
                if (event.isCtrlPressed && event.isShiftPressed && !event.isAltPressed) {
                    when (event.key) {
                        Key.W -> { state.selectCursorWord(); speechOffset = 0; speechPart = 1; return@onPreviewKeyEvent true }
                        Key.U -> { state.selectCursorLine(); speechOffset = 0; speechPart = 1; return@onPreviewKeyEvent true }
                        Key.Y -> { state.selectPreviousOutputLine(); speechOffset = 0; speechPart = 1; return@onPreviewKeyEvent true }
                        Key.O -> {
                            if (onOpenPath != null) {
                                val path = state.selectedPath()
                                if (path != null) {
                                    onOpenPath(path)
                                    return@onPreviewKeyEvent true
                                }
                            }
                        }
                    }
                }
                // --- Reverse history search (Ctrl-R): while the overlay is open, keys drive it, not the PTY ---
                if (state.reverseSearch.query != null) {
                    when {
                        event.key == Key.Escape -> state.reverseSearch.close()
                        event.key == Key.Enter -> state.reverseSearch.accept()
                        // Another Ctrl-R (or ↑) — to the next (older) match; ↓ — to newer.
                        (event.isCtrlPressed && event.key == Key.R) || event.key == Key.DirectionUp ->
                            state.reverseSearch.next()
                        event.key == Key.DirectionDown -> state.reverseSearch.prev()
                        // Delete — remove the selected command from history (manual cleanup), overlay open.
                        event.key == Key.Delete -> state.reverseSearch.deleteSelected()
                        event.key == Key.Backspace -> state.reverseSearch.backspace()
                        else -> {
                            val cp = event.utf16CodePoint
                            if (cp in 0x20..0xFFFF && !event.isCtrlPressed && !event.isAltPressed) {
                                state.reverseSearch.append(cp.toChar().toString())
                            }
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                // Ctrl-R — open reverse history search (intercept from the shell, show our own overlay).
                if (event.isCtrlPressed && event.key == Key.R) {
                    state.reverseSearch.open()
                    return@onPreviewKeyEvent true
                }
                // Shift+Tab — cycle autocomplete suggestion alternatives. Swallowed whenever a ghost
                // is on screen, even one that cannot be accepted yet: letting it through sends ESC[Z,
                // which the engine reads as navigation and drops the line it is tracking.
                val ghostOnScreen = state.hasSuggestion || state.suggestionTail != null
                if (event.isShiftPressed && event.key == Key.Tab && ghostOnScreen) {
                    state.cycleSuggestion()
                    return@onPreviewKeyEvent true
                }
                // Clipboard chords: Ctrl+Shift+C/V and the X11 pair Ctrl+Insert / Shift+Insert.
                // Plain Ctrl+C stays SIGINT and bare Insert stays CSI 2~ — see [clipboardChord].
                val clipboard = clipboardChord(
                    ctrl = event.isCtrlPressed,
                    shift = event.isShiftPressed,
                    alt = event.isAltPressed,
                    insertKey = event.isInsertKey(),
                    key = event.key,
                )
                if (clipboard != null) {
                    when (clipboard) {
                        ClipboardChord.Copy -> copySelection()
                        ClipboardChord.Paste -> pasteFromClipboard()
                    }
                    return@onPreviewKeyEvent true
                }
                // Shell integration (OSC 133) jumps, kitty's chords: Ctrl+Shift+Z/X between command
                // prompts. The chord is claimed only while marks exist AND the primary buffer is
                // on screen (on the alternate screen the rows are a TUI's, not the marked ones),
                // and then always consumed — at the end of the jump list a fall-through would
                // reach the PTY as 0x1A/0x18 and suspend the foreground job. Otherwise it falls
                // through to the PTY, as before.
                val jumpKey = event.key == Key.Z || event.key == Key.X
                if (event.isCtrlPressed && event.isShiftPressed && jumpKey) {
                    if (state.commandMarks.isNotEmpty() && !state.altScreen) {
                        jumpToCommand(forward = event.key == Key.X)
                        return@onPreviewKeyEvent true
                    }
                }
                val bytes = mapTerminalKey(
                    key = event.key,
                    ctrl = event.isCtrlPressed,
                    codePoint = event.utf16CodePoint,
                    alt = event.isAltPressed,
                    shift = event.isShiftPressed,
                    applicationCursor = state.applicationCursorKeys,
                    applicationKeypad = state.applicationKeypad,
                )
                if (bytes != null) {
                    state.clearSelection()
                    textToolbar.hide()
                    // Tab with an autocomplete suggestion — accept it (fish-style), don't send to the shell.
                    // Without a suggestion Tab goes to the PTY as usual (server-side completion isn't broken).
                    if (bytes == "\t" && state.hasSuggestion) {
                        state.acceptSuggestion()
                    } else {
                        state.typeInput(bytes)
                    }
                    true
                } else {
                    false
                }
              }
              .focusable()
      ) {
      Text(
        text = structural,
        style = structuralStyle,
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            // bottom += bottomSlack — an empty gap below the content so the live grid sticks to the
            // viewport top rather than leaving a peeked scrollback row above (see bottomSlack).
            .padding(start = PADDING_DP.dp, top = PADDING_DP.dp, end = PADDING_DP.dp, bottom = PADDING_DP.dp + bottomSlack)
            // Scroll height is set explicitly (contentHeight) from cellHeight, not the Text font metrics.
            .height(contentHeight)
            .fillMaxWidth()
            .onGloballyPositioned { layoutCoords = it }
            .terminalGestures(
                state, metrics, hover, closed, touchInput, funnelAvailable, focusRequester,
                imeFocusRequester, onOpenPath, ::pastePrimaryOrClipboard, ::copySelection, ::publishPrimary, ::showCopyMenu,
            ),
      )
      // Touch input: an invisible field captures soft-keyboard characters ([ImeFunnelField]), holding
      // no text of its own. Stood down while the search panel is open: two fields fighting over the
      // soft keyboard would send the query into the PTY.
      if (funnelAvailable) {
          ImeFunnelField(
              name = stringResource(Res.string.term_keyboard_input),
              modifier = Modifier.focusRequester(imeFocusRequester),
              keyboardOptions = KeyboardOptions(
                  capitalization = KeyboardCapitalization.None,
                  autoCorrectEnabled = false,
                  keyboardType = KeyboardType.Ascii,
                  imeAction = ImeAction.None,
              ),
          ) { raw ->
              // The funnel reports real input only, so sticky-ctrl never burns on an empty delta.
              val out = imeTransform?.invoke(raw) ?: raw
              if (out.isNotEmpty()) {
                  // The vault's idle auto-lock sees no key event for this path (the soft keyboard
                  // is its own window), and typing into a session is the plainest evidence there
                  // is that the user is still here.
                  userActivity()
                  state.clearSelection()
                  textToolbar.hide()
                  // While reverse-search is open — the soft keyboard edits the query, not the PTY:
                  // DEL → backspace, Enter(CR) → accept, printable chars → into the query.
                  if (state.reverseSearch.query != null) {
                      for (ch in out) when (ch.code) {
                          127, 8 -> state.reverseSearch.backspace() // DEL / BS
                          13, 10 -> state.reverseSearch.accept() // CR / LF — accept
                          else -> if (ch.code >= 0x20) state.reverseSearch.append(ch.toString())
                      }
                  } else {
                      state.typeInput(out) // feeds autocomplete (soft keyboard), then goes to the PTY
                  }
              }
          }
      }

      }

      TerminalCursor(state, screen, metrics, scroll, textStyle, measurer, sized, closed)

      // Reverse history search overlay (Ctrl-R): a bottom panel with the current query and matches
      // (selected — cyan). Enter inserts, Esc closes, another Ctrl-R/arrows page through.
      val rsQuery = state.reverseSearch.query
      if (rsQuery != null && !closed) {
          val matches = state.reverseSearch.results
          val shown = matches.take(REVERSE_SEARCH_ROWS)
          Column(
              Modifier
                  .align(Alignment.BottomStart)
                  .fillMaxWidth()
                  .background(Skerry.colors.railBg.copy(alpha = 0.94f))
                  .padding(horizontal = 10.dp, vertical = 6.dp),
          ) {
              Text(
                  text = stringResource(Res.string.terminal_reverse_search_prompt, rsQuery),
                  style = textStyle.copy(color = Skerry.colors.dim),
              )
              if (shown.isEmpty()) {
                  Text(stringResource(Res.string.terminal_reverse_search_no_matches), style = textStyle.copy(color = Skerry.colors.faint))
              } else {
                  shown.forEachIndexed { i, cmd ->
                      val selected = i == state.reverseSearch.index.mod(matches.size.coerceAtLeast(1))
                      Text(
                          text = cmd,
                          maxLines = 1,
                          style = textStyle.copy(
                              color = if (selected) Skerry.colors.cyan else Skerry.colors.textMid,
                              fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                          ),
                      )
                  }
              }
          }
      }

      if (touchInput && !closed) TerminalHandles(state, metrics, scroll)

      // Command-mark gutter (OSC 133): the left padding strip, above the (input-only) text
      // underlay and below the overlays that follow. Composes nothing until the shell reports
      // a mark, so an ordinary session draws and hits exactly what it did before.
      val markColors = remember(termTheme) {
          MarkColors(
              ok = termTheme.ansi[2],
              fail = termTheme.ansi[1],
              // 0.55 keeps the dim marker above the 3:1 non-text contrast floor on light themes.
              dim = termTheme.foreground.copy(alpha = 0.55f),
          )
      }
      CommandMarkGutter(
          state,
          metrics.cellHeight,
          scrollPx = { scroll.value.toFloat() },
          colors = markColors,
          width = PADDING_DP.dp,
          topInset = PADDING_DP.dp,
          modifier = Modifier.align(Alignment.TopStart),
          onExplain = onExplainFailedCommand?.let { explain -> { mark -> explain(mark) } },
      )

      // Sharing hint under the cursor (see [cursorOverlay]): positioned from the bottom edge, so it
      // tracks the line being typed into — the live screen keeps the cursor on one of the last rows,
      // and measuring from the top would need the scrollback offset the canvas owns.
      cursorOverlay?.let { slot ->
          val (caretX, caretY) = caretOffsetPx(
              cursorRow = state.cursorRow,
              cursorCol = state.cursorCol,
              snapshotRows = state.screen.size,
              metrics = metrics,
              scrollPx = scroll.value.toFloat(),
          )
          slot(
              Modifier.align(Alignment.TopStart).offset(
                  x = PADDING_DP.dp + with(density) { caretX.toDp() },
                  y = PADDING_DP.dp + with(density) { caretY.toDp() },
              ),
          )
      }

      // Find-in-output panel (⌘F / Ctrl+Shift+F, or the mobile keybar's magnifier). Pinned to the
      // pane's top edge over the terminal: on a phone it spans the width (its controls would not
      // fit otherwise), on desktop it hugs the right corner like a browser's find bar.
      if (searchOpen && !closed) {
          if (touchInput) {
              TerminalSearchBar(state, expand = true, modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(6.dp))
          } else {
              TerminalSearchBar(state, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp))
          }
      }

      // Transient "Copied" confirmation over the top of the terminal (right-click / Ctrl+Shift+C /
      // touch "Copy"). Same overlay slot and visual language as the DisconnectedBanner in TerminalView.
      CopiedBanner(copiedNonce, Modifier.align(Alignment.TopCenter), announced = true)

      // The saved password offered to a sudo prompt (issue #360). Bottom edge, not the top one the
      // copy flash and the find bar share: the prompt it answers is on one of the last rows, and the
      // hint has to be read together with it. Nothing is sent until Enter is pressed - see
      // [SudoPasswordOffer] - so this line is the whole of the user's warning that the client is
      // holding a secret ready, and it is announced as well as drawn.
      // Read once: two reads of a snapshot value could straddle a commit and announce a hint the
      // frame does not draw. The account and host are named because the client cannot tell it is
      // still talking to them - an inner ssh or su leaves the prompt looking the same.
      val sudoOffer = state.sudoOffer && !closed
      val sudoHint = stringResource(Res.string.term_sudo_offer, state.sudoAccount)
      // The sudo prompt outranks the jump announcement — both share the one live region. When it
      // takes the region the stale jump text is dropped, or the region would re-announce a
      // minutes-old jump the moment the offer clears.
      LaunchedEffect(sudoOffer) {
          if (sudoOffer) {
              terminalAnnouncement = ""
              copyFailureCount = 0
              copySuccess = false
          }
      }
      val rejected = state.rejectedInput
      var dismissed by remember(state) { mutableStateOf(0L) }
      LaunchedEffect(state, rejected) {
          if (rejected != dismissed) {
              delay(5000)
              dismissed = rejected
          }
      }
      val inputWarning = if (rejected != dismissed && !closed) stringResource(Res.string.term_input_rejected) else ""
      if (inputWarning.isNotEmpty()) {
          TerminalOverlayBanner(
              icon = "warning",
              text = inputWarning,
              accent = Skerry.colors.amber,
              background = Skerry.colors.bannerScrim,
              modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
              announced = true,
          )
      }
      StatusAnnouncer(if (inputWarning.isNotEmpty()) inputWarning else if (sudoOffer) sudoHint else
          copyFailureAnnouncement.ifEmpty { copySuccessAnnouncement.ifEmpty { terminalAnnouncement } })
      if (sudoOffer) {
          TerminalOverlayBanner(
              icon = "password",
              text = sudoHint,
              accent = Skerry.colors.amber,
              background = Skerry.colors.bannerScrim,
              modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
              announced = true,
          )
      }
    }
}
