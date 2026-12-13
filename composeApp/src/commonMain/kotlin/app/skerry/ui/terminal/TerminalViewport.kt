package app.skerry.ui.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.skerry.shared.terminal.CursorShape
import app.skerry.shared.terminal.TermCell
import app.skerry.shared.terminal.highlight.applyTo
import app.skerry.shared.terminal.searchTerminal
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Cursor blink half-period (ms), matching xterm's ~530ms phase. */
private const val CURSOR_BLINK_MS = 530L

/**
 * Cells the link-underline passes (4-6) must not paint: an app underline is already there (no
 * double line), or the cell is concealed (SGR 8) and the underline would trace the hidden run.
 */
private fun TermCell.blocksLinkUnderline(): Boolean = style.underline || style.hidden

/** Rows the glyph-run cache may hold - several draw windows; see the cache's comment. */
private const val GLYPH_RUN_CACHE_ROWS = 512

/**
 * Glyph runs the cache may hold across all rows. A row of alternating colors is a run per cell, so
 * the row cap alone would let a wide screen of them keep hundreds of thousands of runs and layouts.
 */
private const val GLYPH_RUN_CACHE_RUNS = 16_384

/** Radius of the touch selection handle's dot, and its finger hit-test radius. */
private const val HANDLE_RADIUS_DP = 7

@Composable
internal fun TerminalViewport(
    state: TerminalScreenState,
    screen: List<List<TermCell>>,
    metrics: TerminalMetrics,
    scroll: ScrollState,
    viewportSize: IntSize,
    textStyle: TextStyle,
    measurer: TextMeasurer,
    hoveredPath: HoveredPath?,
) {
    val density = LocalDensity.current
    val termTheme = LocalTerminalTheme.current
    val selectionBg = termTheme.selection
    val selectedDefault = selectionBg.compositeOver(termTheme.background)
    // Glyph styles depend on the base style, palette, theme and pixel density. The bounded cache
    // also owns the row-layout generation: eviction keeps its identity, input changes replace it.
    // Per-style/category lookup avoids allocating derived TermStyles on hits; session switches
    // drop the old session's styles even if the font and palette happen to match.
    val glyphStyleCache = remember(state, textStyle, state.palette, termTheme, density) {
        GlyphStyleCache()
    }

    // The PathEffect for dotted/dashed underline depends only on cell height (constant at a fixed font)
    // — compute it once, not per underlined run in the draw phase.
    val underlineEffects = remember(metrics) {
        val t = (metrics.cellHeight / 14f).coerceAtLeast(1f)
        UnderlineEffects(
            dotted = PathEffect.dashPathEffect(floatArrayOf(t, t)),
            dashed = PathEffect.dashPathEffect(floatArrayOf(t * 4f, t * 3f)),
        )
    }

    val sel = state.selection
    val palette = state.palette // OSC 4/104 index overrides; empty — theme defaults
    // Search hits are found for the visible rows only, not taken from the state's match list:
    // that list is rebuilt on a throttle (a pass over a 50 000-row scrollback is expensive),
    // so during streaming output it can lag by a snapshot — and a highlight painted from
    // stale rows would sit on the wrong lines. Rescanning ~50 rows per change is cheap.
    val currentHit = state.search.currentMatch
    // The same window the draw loop below walks, so a hit on the partly visible slack row is
    // highlighted too. derivedStateOf, not a plain read of scroll.value: this sits in
    // composition, and the raw value changes every pixel of a drag — the window changes per row.
    // Keys use the content VERSION, not the list: a remember key compares with equals(), and
    // a structural list compare walks the scrollback on the Main thread on every publish.
    // `state` stays in every version-keyed remember: the version is monotonic per EMULATOR,
    // and an in-place session switch (mobile keeps the composition slot) could land on a
    // coinciding counter — the state reference restores the per-session scope the screen
    // instance used to provide.
    val screenVersion = state.screenContentVersion
    val searchWindow by remember(state, metrics, viewportSize, screenVersion) {
        derivedStateOf {
            visibleRowWindow(scroll.value.toFloat(), viewportSize.height.toFloat(), metrics.cellHeight, screen.size)
        }
    }
    // The viewport bottom is what an incremental search re-selects around, and only the render
    // layer knows the scroll position — so it keeps the state's anchor current.
    LaunchedEffect(state, searchWindow) { state.search.setAnchorRow(searchWindow.last) }
    val hitsByRow = remember(
        state, screenVersion, state.search.query, state.search.caseSensitive, state.search.regex, searchWindow,
    ) {
        val query = state.search.query
        if (query.isNullOrEmpty()) {
            emptyMap()
        } else {
            searchTerminal(
                screen = screen,
                query = query,
                caseSensitive = state.search.caseSensitive,
                regex = state.search.regex,
                fromRow = searchWindow.first,
                toRow = searchWindow.last + 1,
            ).matches.groupBy { it.row }
        }
    }
    val highlightByRow = rememberRowHighlights(state, screen, searchWindow)
    val linkScanCache = remember(state) { LinkScanCache() }
    // Plain-text URLs for the visible window: a URL cut by a soft wrap spans several rows,
    // and its chain is matched once; unchanged blocks survive publishes. Outside the draw
    // phase like hitsByRow above - computed inline it re-flattened and
    // re-regexed the same rows on every repaint, sixty times a second during a scroll drag.
    // searchWindow contains the draw window (unpadded viewport height); a fast drag inherits the known,
    // self-healing one-frame race as the search highlight - not new here; clicks resolve
    // links from a fresh snapshot, never from this map.
    val linksByRow = remember(state, screenVersion, searchWindow) {
        linkScanPasses++
        linkSpansByRow(screen, searchWindow, linkScanCache)
    }
    // Glyph runs and layouts per row, kept across publishes for the rows that did not change
    // (see RowRenderCache): segmentation is O(row) with a per-run allocation, and laying out
    // every run of every row again on each publish is most of what a streaming frame costs.
    // The highlight instance is part of an entry's validity — a rebuilt highlight (cursor
    // move through the live line) must re-segment its row.
    val rowRenderCache = remember(state) { RowRenderCache(GLYPH_RUN_CACHE_ROWS, GLYPH_RUN_CACHE_RUNS) }
    val graphics = LocalGraphicsContext.current
    val rowDrawingCache = remember(state, graphics, glyphStyleCache, metrics) { RowDrawingCache(graphics) }
    DisposableEffect(rowDrawingCache) { onDispose { rowDrawingCache.close() } }
    // clipToBounds after padding: the scrollback row at the scroll boundary is drawn at top=-chh and
    // would otherwise spill into the top padding zone (desktop has no default clip, unlike Android)
    // — after `clear` the command row would peek there. The clip cuts it at the content edge.
    Canvas(Modifier.fillMaxSize().padding(PADDING_DP.dp).clipToBounds()) {
        val scrollPx = scroll.value.toFloat()
        val cw = metrics.cellWidth
        val chh = metrics.cellHeight
        // Only the rows intersecting the viewport (±1 row of slack; clipToBounds cuts the
        // spill): walking all of scrollback per repaint is O(history) of wasted work
        // whenever output streams while the user sits scrolled up in history. The search
        // highlight above derives its window from the same helper.
        val drawWindow = visibleRowWindow(scrollPx, size.height, chh, screen.size)
        val windowCells = (drawWindow.last - drawWindow.first + 1) * (screen.firstOrNull()?.size ?: 0)
        val start = sel?.start
        val end = sel?.end
        rowDrawingCache.retain(drawWindow)
        rowRenderCache.fitWindow(windowCells)
        glyphStyleCache.fitWindow(windowCells)
        for (r in drawWindow) {
            val top = r * chh - scrollPx
            val row = screen[r]
            // 1) Cell backgrounds — collapse same-color runs; stretch the trailing run to the viewport edge.
            var defaultBackground = termTheme.background.alpha == 1f
            var c = 0
            while (c < row.size) {
                val color = cellBgColor(row[c].style, palette, termTheme)
                if (color == null) { c++; continue }
                defaultBackground = false
                val s = c; c++
                while (c < row.size && cellBgColor(row[c].style, palette, termTheme) == color) c++
                val left = s * cw
                val right = if (c >= row.size) size.width else c * cw
                drawRect(color, topLeft = Offset(left, top), size = Size(right - left, chh))
            }
            // Linear selection spans at most one interval per row. On plain rows the
            // backdrop is known, so blend once instead of reading every selected pixel.
            if (start != null && end != null && r in start.row..end.row) {
                val from = if (r == start.row) start.col.coerceIn(0, row.size) else 0
                val to = if (r == end.row) end.col.coerceIn(0, row.size) else row.size
                if (to > from) drawRect(
                    if (defaultBackground) selectedDefault else selectionBg,
                    topLeft = Offset(from * cw, top), size = Size((to - from) * cw, chh),
                )
            }
            // 2b) Search hits — over the background like the selection, under the glyphs. The
            // selected hit is washed stronger so it is findable among the others.
            hitsByRow[r]?.forEach { hit ->
                val left = hit.startCol * cw
                drawRect(
                    if (hit == currentHit) termTheme.searchCurrentMatch else termTheme.searchMatch,
                    topLeft = Offset(left, top),
                    size = Size((hit.endCol - hit.startCol) * cw, chh),
                )
            }
            // 3) Glyphs — segment the row into runs (see glyphRuns): consecutive same-style ASCII
            // cells are drawn with one drawText (the fast monospace case), while each non-ASCII glyph
            // (mc box-drawing, CJK, symbols) is drawn at its own column separately: a fallback font
            // gives a non-cellWidth advance, and a long run would accumulate drift (ragged box
            // horizontals, colored rows sliding). A wide cell — span=2.
            val rowEntry = rowRenderCache.entry(r, row, highlightByRow[r])
            translate(top = top) {
                rowDrawingCache.draw(r, rowEntry, this, IntSize(size.width.roundToInt(), chh.roundToInt())) {
                    val runs = rowEntry.runs
                    for (i in runs.indices) {
                        val run = runs[i]
                        val x = run.col * cw
                        if (run.text.isNotBlank()) {
                            val style = glyphStyleCache.style(run.style, run.kind) {
                                run.kind.applyTo(run.style).toGlyphStyle(textStyle, palette, termTheme)
                            }
                            val layout = rowEntry.layout(i, glyphStyleCache)
                                ?: measureGlyphText(measurer, run.text, style).also { rowEntry.storeLayout(i, it) }
                            drawText(layout, color = style.color, topLeft = Offset(x, 0f))
                        }
                        // Draw the underline across the full run width, including under spaces (like xterm).
                        if (run.style.underline) drawCellUnderline(run.style, x, 0f, run.span * cw, chh, palette, underlineEffects, termTheme)
                    }
                }
            }
            // 4) Hyperlinks (OSC 8) are underlined in a separate pass — runs of adjacent cells with
            // one URI; skip those already underlined by the app (SGR) to avoid duplicating. Only
            // a URI Ctrl+click would open: a file:// link is a path, underlined on hover (pass 6).
            var h = 0
            while (h < row.size) {
                val uri = row[h].hyperlink
                if (uri == null) { h++; continue }
                val from = h
                while (h < row.size && row[h].hyperlink == uri) h++
                val to = h
                if (!isSafeLinkUri(uri)) continue
                // blocksLinkUnderline skips concealed cells (SGR 8) in all three link passes:
                // LINK_UNDERLINE_STYLE carries its own color and hidden=false, so it bypasses
                // underlineDrawColor's hidden gate and would trace the hidden run's position.
                // Hit-testing refuses them too (openableLinkAt / filePathSpanAt).
                var k = from
                while (k < to) {
                    if (row[k].blocksLinkUnderline()) { k++; continue } // app already underlines — don't duplicate
                    val runStart = k
                    while (k < to && !row[k].blocksLinkUnderline()) k++
                    drawCellUnderline(LINK_UNDERLINE_STYLE, runStart * cw, top, (k - runStart) * cw, chh, palette, underlineEffects, termTheme)
                }
            }
            // 5) Plain-text URLs (no OSC 8) — http(s)/ftp printed as bare text (MOTD, curl output)
            // are underlined like hyperlinks so Ctrl+click can open them; skip cells already
            // carrying an OSC 8 URI (pass 4) or an app underline (pass 3) to avoid a double line.
            // Spans come from the whole soft-wrap chain, so a URL cut at the right margin keeps
            // its underline on the row it continues on.
            for (link in linksByRow[r].orEmpty()) {
                var k = link.start
                while (k < link.endExclusive) {
                    if (row[k].hyperlink != null || row[k].blocksLinkUnderline()) { k++; continue }
                    val runStart = k
                    while (k < link.endExclusive && row[k].hyperlink == null && !row[k].blocksLinkUnderline()) k++
                    drawCellUnderline(LINK_UNDERLINE_STYLE, runStart * cw, top, (k - runStart) * cw, chh, palette, underlineEffects, termTheme)
                }
            }
            // 6) The file path under Ctrl+hover — underlined only while pointed at (unlike URLs,
            // which are always underlined): every second line of a listing holds a path, and
            // marking them all would read as noise rather than as an affordance.
            hoveredPath?.takeIf { it.row == r }?.let { hover ->
                var k = hover.span.start
                while (k < hover.span.endExclusive && k < row.size) {
                    if (row[k].blocksLinkUnderline()) { k++; continue }
                    val runStart = k
                    while (k < hover.span.endExclusive && k < row.size && !row[k].blocksLinkUnderline()) k++
                    drawCellUnderline(LINK_UNDERLINE_STYLE, runStart * cw, top, (k - runStart) * cw, chh, palette, underlineEffects, termTheme)
                }
            }
        }
    }
}

@Composable
internal fun TerminalCursor(
    state: TerminalScreenState,
    screen: List<List<TermCell>>,
    metrics: TerminalMetrics,
    scroll: ScrollState,
    textStyle: TextStyle,
    measurer: TextMeasurer,
    sized: Boolean,
    closed: Boolean,
) {
    val density = LocalDensity.current
    val termTheme = LocalTerminalTheme.current
    val cursorBg = termTheme.cursor
    val cursorFg = termTheme.cursorText
    val cursorRow = state.cursorRow
    val cursorCol = state.cursorCol
    // Cursor blink phase: with blink on, toggle a boolean once per half-period; otherwise the cursor
    // stays solid. The cursor is drawn as an overlay (see below), so blinking repaints only a small
    // Canvas, not the whole screen text.
    // A State object, not a delegated property: the blink phase is read ONLY inside the cursor
    // overlay's draw lambda, so each 530ms toggle invalidates that one small canvas's draw and
    // never recomposes this screen - a composition-time read here made every idle pane recompose
    // twice a second, per pane, focused or not.
    val blinkOn = remember { mutableStateOf(true) }
    LaunchedEffect(state.cursorBlink, state.cursorVisible, closed) {
        if (!state.cursorBlink || !state.cursorVisible || closed) {
            blinkOn.value = true
            return@LaunchedEffect
        }
        while (true) {
            blinkOn.value = true
            delay(CURSOR_BLINK_MS)
            blinkOn.value = false
            delay(CURSOR_BLINK_MS)
        }
    }
    val cursorComposed = sized && !closed && state.cursorVisible
    val cursorGlyphStyle = remember(textStyle, termTheme) { textStyle.copy(color = cursorFg) }
    // "Ghost" — a muted theme text color (not a hardcoded light one): on light themes (Solarized Light)
    // a translucent white on a cream background was invisible.
    val ghostStyle = remember(textStyle, termTheme) { textStyle.copy(color = termTheme.foreground.copy(alpha = 0.45f)) }

    // Cursor overlay over the text per the DECSCUSR shape. Block — fill the cell + redraw the char in
    // a contrasting color; Underline — a bar at the bottom; Bar — a vertical line on the left. Geometry
    // uses the same monospace metric as the text, offset by the scroll. The blink phase gates
    // the DRAW, not the composition: the canvas stays composed while the cursor exists, and the
    // 530ms toggle repaints only this overlay.
    if (cursorComposed && screen.isNotEmpty()) {
        val thickness = with(density) { 2.dp.toPx() }
        // A concealed cell (SGR 8) must stay unreadable under the block cursor too: the text
        // pass renders it transparent (TerminalGlyphs.toSpanStyle), and redrawing it here in
        // the contrast color would reveal the one character the host asked to hide.
        val glyph = screen.getOrNull(cursorRow)?.getOrNull(cursorCol)
            ?.takeUnless { it.style.hidden }?.text
        Canvas(Modifier.fillMaxSize().padding(PADDING_DP.dp)) {
            if (!blinkOn.value) return@Canvas
            val x = cursorCol * metrics.cellWidth
            val y = cursorRow * metrics.cellHeight - scroll.value.toFloat()
            when (state.cursorShape) {
                CursorShape.Block -> {
                    drawRect(cursorBg, topLeft = Offset(x, y), size = Size(metrics.cellWidth, metrics.cellHeight))
                    if (!glyph.isNullOrBlank()) {
                        drawGlyphText(measurer, glyph, Offset(x, y), cursorGlyphStyle)
                    }
                }
                CursorShape.Underline -> drawRect(
                    cursorBg,
                    topLeft = Offset(x, y + metrics.cellHeight - thickness),
                    size = Size(metrics.cellWidth, thickness),
                )
                CursorShape.Bar -> drawRect(
                    cursorBg,
                    topLeft = Offset(x, y),
                    size = Size(thickness, metrics.cellHeight),
                )
            }
        }
    }

    // Autocomplete "ghost": draw the suggestion tail in gray from the cursor position (fish/zsh-style).
    // Same monospace geometry as the cursor; Tab (desktop) and the `tab` keycap (mobile) accept it.
    // It continues what the cursor row shows, so text and ghost always read as one command. In
    // alt-screen (vim/htop) there's no suggestion — [suggestionTail] is already cleared there.
    if (!closed && screen.isNotEmpty()) {
        Canvas(Modifier.fillMaxSize().padding(PADDING_DP.dp).clipToBounds()) {
            // Tail and cursor are read here, in the draw phase, rather than in composition: the tail
            // changes on each published snapshot and on Shift+Tab, and reading it above would
            // recompose the whole terminal to repaint one overlay. Reading the cursor alongside it
            // keeps both from the same snapshot even if one lands between composition and draw.
            val ghost = state.suggestionTail ?: return@Canvas
            val x = state.cursorCol * metrics.cellWidth
            val y = state.cursorRow * metrics.cellHeight - scroll.value.toFloat()
            drawGlyphText(measurer, ghost, Offset(x, y), ghostStyle)
        }
    }
}

@Composable
internal fun TerminalHandles(state: TerminalScreenState, metrics: TerminalMetrics, scroll: ScrollState) {
    val handleColor = LocalTerminalTheme.current.cursor
    val handleRadiusPx = with(LocalDensity.current) { HANDLE_RADIUS_DP.dp.toPx() }
    val sel = state.selection
    val anchors = sel?.takeIf { !it.isEmpty }?.let { selectionHandleAnchors(it, metrics) }
    if (anchors != null) {
        val (startAnchor, endAnchor) = anchors
        Canvas(Modifier.fillMaxSize().padding(PADDING_DP.dp)) {
            val dy = -scroll.value.toFloat()
            drawSelectionHandle(startAnchor.copy(y = startAnchor.y + dy), handleRadiusPx, metrics.cellHeight, SelectionHandle.START, handleColor)
            drawSelectionHandle(endAnchor.copy(y = endAnchor.y + dy), handleRadiusPx, metrics.cellHeight, SelectionHandle.END, handleColor)
        }
    }
}
