package app.skerry.shared.terminal

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Complete OSC commands only. The streaming parser owns buffering, limits and cancellation. */
internal class OscCommands(
    private val respond: (String) -> Unit,
    private val onClipboardCopy: (String) -> Unit,
    private val clipboardWriteEnabled: () -> Boolean,
    private val shellMark: (String) -> Unit,
    private val stepMark: (String) -> Unit,
) {
    var title: String = ""
        private set

    // Window title stack (XTWINOPS CSI 22/23 t): vim/tmux save the title on entry and restore it
    // on exit. Capped against an untrusted server that could push without ever popping.
    private val titleStack = ArrayDeque<String>()

    // Active OSC 8 hyperlink (URI) — attached to printed cells until closed by an empty URI.
    var currentHyperlink: String? = null
        private set
    // The last URI opened, kept so a re-opened link reuses its instance (see setHyperlink).
    private var lastHyperlink: String? = null

    /** Working directory the shell last reported (OSC 7), or `null` until it does. */
    var workingDirectory: String? = null
        private set

    // Palette overrides (OSC 4): index 0..255 → Rgb. Empty means theme defaults are used.
    // The renderer consults this layer when resolving TermColor.Indexed.
    private val paletteOverrides = HashMap<Int, TermColor.Rgb>()

    // Cache of the immutable palette snapshot: rebuilt only on mutation (paletteDirty), so
    // publishSnapshot() returns the SAME reference across frames — otherwise Compose's
    // referential-equality check would see the state as "dirty" and a HashMap would be allocated
    // on every feed.
    private var paletteCache: Map<Int, TermColor.Rgb> = emptyMap()
    private var paletteDirty = false

    /** Snapshot of palette overrides (OSC 4) for the renderer; empty until the application sets any. */
    fun paletteSnapshot(): Map<Int, TermColor.Rgb> {
        if (paletteDirty) {
            paletteCache = if (paletteOverrides.isEmpty()) emptyMap() else HashMap(paletteOverrides)
            paletteDirty = false
        }
        return paletteCache
    }

    // Theme colors for OSC 10/11/12 and OSC 4 queries; null until the UI supplies them, and until
    // then a query goes unanswered rather than answered with colors the user does not see.
    private var colors: TerminalColors? = null

    /** The colors to report to color queries (see [TerminalColors]). Call from the owner coroutine. */
    fun applyColors(colors: TerminalColors?) {
        this.colors = colors
    }


    fun reset() {
        currentHyperlink = null
        paletteOverrides.clear()
        paletteDirty = true
        title = ""
        titleStack.clear()
    }

    // Whether the OSC being finished ended in BEL rather than ST: a color reply goes back in the
    // terminator the query used, as xterm does — some clients wait for the one they sent.
    private var oscEndsWithBel = false

    /**
     * OSC 0/1/2 — the window title. C0/C1/DEL are stripped from it: a server must not corrupt the
     * tab UI or smuggle control bytes into consumers of the string (logs, etc). Format characters
     * go with them — the title is also the name of the tab's close button, and a bidi override in
     * it can make "Close prod-db-01" read as another session.
     *
     * Capped as well as filtered: MAX_OSC_LEN is 4 MiB (shared with the graphics path), and the
     * title is laid out on the tab, in its tooltip and in the close button's name — three passes
     * over whatever a host chose to send. The cap counts UTF-16 units, so it can land between the
     * halves of a surrogate pair and leave a lone high surrogate — U+FFFD on the tab, in its
     * tooltip and in the close button's name. Drop it rather than draw the replacement glyph.
     */
    private fun setTitle(rest: String) {
        title = rest.asSequence()
            .filter { (it.code in 0x20..0x7e || it.code >= 0xa0) && isTitleChar(it) }
            .take(MAX_TITLE_CHARS)
            .joinToString("")
            .dropLastWhile { it.isHighSurrogate() }
    }

    fun dispatch(osc: CharSequence, bel: Boolean) {
        oscEndsWithBel = bel
        // OSC bytes were accumulated as characters 1:1 (byte->char), but the payload is UTF-8 (window
        // title, hyperlink URI; the terminal is UTF-8-only overall, like the Ground state). The whole
        // payload is decoded at once: ASCII subcommands (base64 OSC 52, color specs) are unaffected by
        // decoding, broken sequences become U+FFFD instead of mojibake.
        val s = ByteArray(osc.length) { osc[it].code.toByte() }.decodeToString()
        val sep = s.indexOf(';')
        // A code-only OSC (no ';') is valid — e.g. `OSC 104 ST` (reset the whole palette).
        val code = (if (sep < 0) s else s.substring(0, sep)).toIntOrNull() ?: return
        val rest = if (sep < 0) "" else s.substring(sep + 1)
        when (code) {
            0, 1, 2 -> setTitle(rest)
            4 -> setPalette(rest)     // OSC 4 ; index ; spec [ ; index ; spec ... ]
            in DYNAMIC_FOREGROUND..DYNAMIC_CURSOR -> queryDynamicColors(code, rest) // OSC 10/11/12 ; ?
            7 -> setWorkingDirectory(rest) // OSC 7 ; file://host/path — the shell's cwd
            8 -> setHyperlink(rest)   // OSC 8 ; params ; URI
            52 -> setClipboard(rest)  // OSC 52 ; Pc ; Pd
            104 -> resetPalette(rest) // OSC 104 [ ; index ... ]  (empty = whole palette)
            133 -> shellMark(rest)    // OSC 133 ; A/B/C/D[;exit] — semantic command marks
            STEP_MARK_OSC -> stepMark(rest) // OSC 8375 ; token ; exit code  (runbook step boundary)
        }
    }

    /** OSC 7: the shell's cwd. A rejected payload leaves the last good directory in place. */
    private fun setWorkingDirectory(rest: String) {
        parseWorkingDirectory(rest)?.let { workingDirectory = it }
    }

    /**
     * OSC 52: `Pc;Pd`. Pd is base64 text to write to the clipboard (via [onClipboardCopy]).
     * Pd == `?` is a server request to READ the clipboard; deliberately ignored (the user's
     * clipboard is never handed to the server). Invalid base64 is silently discarded. The whole
     * write path is gated behind [clipboardWriteEnabled] (default off): an untrusted server must not
     * silently replace the system clipboard until the user opts in.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun setClipboard(rest: String) {
        if (!clipboardWriteEnabled()) return // opt-in gate — a server can't touch the clipboard by default
        val data = rest.substringAfter(';', "")
        if (data.isEmpty() || data.startsWith("?")) return // empty or a read request — clipboard not handed over
        val text = runCatching { Base64.decode(data).decodeToString() }.getOrNull() ?: return
        if (text.length > MAX_CLIPBOARD_LEN) return // anti-flood: server can't dump megabytes into the system clipboard
        onClipboardCopy(text)
    }

    /**
     * OSC 4: `index;spec` pairs, applied in order. A `?` spec asks for the color at that index —
     * answered from the override, the theme or the xterm cube, once [colors] are known. One reply
     * carries every answer, and a sequence gets at most [MAX_COLOR_REPLIES] of them: each query is
     * a few bytes in and thirty out.
     */
    private fun setPalette(rest: String) {
        val parts = rest.split(';')
        val reply = StringBuilder()
        var answered = 0
        var i = 0
        while (i + 1 < parts.size) {
            val idx = parts[i].toIntOrNull()?.takeIf { it in 0..255 }
            val spec = parts[i + 1]
            when {
                idx == null -> {}
                spec != "?" -> parseXColor(spec)?.let { paletteOverrides[idx] = it; paletteDirty = true }
                answered < MAX_COLOR_REPLIES -> paletteColor(idx)?.let { appendColorReply(reply, "4;$idx", it); answered++ }
            }
            i += 2
        }
        if (reply.isNotEmpty()) respond(reply.toString())
    }

    /** What palette [index] looks like on screen, or null while the theme is unknown. */
    private fun paletteColor(index: Int): TermColor.Rgb? {
        val theme = colors ?: return null
        return paletteOverrides[index] ?: if (index < theme.ansi.size) theme.ansi[index] else XtermPalette.rgb(index)
    }

    /**
     * OSC 10/11/12: each `?` asks for a dynamic color — the first for [code], every further
     * parameter for the next one (xterm's rule). Setting these colors is the theme's business, so a
     * color spec is ignored.
     */
    private fun queryDynamicColors(code: Int, rest: String) {
        val theme = colors ?: return
        val reply = StringBuilder()
        rest.split(';').forEachIndexed { k, part ->
            val c = code + k
            if (part != "?" || c > DYNAMIC_CURSOR) return@forEachIndexed
            val rgb = when (c) {
                DYNAMIC_FOREGROUND -> theme.foreground
                DYNAMIC_BACKGROUND -> theme.background
                else -> theme.cursor
            }
            appendColorReply(reply, c.toString(), rgb)
        }
        if (reply.isNotEmpty()) respond(reply.toString())
    }

    /** `OSC <what> ; rgb:RRRR/GGGG/BBBB` in xterm's 16-bit form, closed as the query was. */
    private fun appendColorReply(out: StringBuilder, what: String, rgb: TermColor.Rgb) {
        out.append(ESC_CHAR).append(']').append(what).append(";rgb:")
        out.append(hex16(rgb.r)).append('/').append(hex16(rgb.g)).append('/').append(hex16(rgb.b))
        if (oscEndsWithBel) out.append(BEL_CHAR) else out.append(ESC_CHAR).append('\\')
    }

    private fun hex16(v: Int): String = (v * 257).toString(16).padStart(4, '0')

    /** OSC 104: no arguments resets the whole palette; otherwise resets the listed indices. */
    private fun resetPalette(rest: String) {
        if (rest.isBlank()) { paletteOverrides.clear(); paletteDirty = true; return }
        for (part in rest.split(';')) part.toIntOrNull()?.let { if (paletteOverrides.remove(it) != null) paletteDirty = true }
    }

    /**
     * Parses an X11/xterm color spec into [TermColor.Rgb]: `rgb:R/G/B` (1..4 hex digits per
     * component, scaled to 0..255) and `#RGB`/`#RRGGBB`/`#RRRRGGGGBBBB`. Anything else (`?`, color
     * names) yields null.
     */
    private fun parseXColor(spec: String): TermColor.Rgb? {
        if (spec.startsWith("rgb:")) {
            val ch = spec.substring(4).split('/')
            if (ch.size != 3) return null
            val r = scaleHex(ch[0]) ?: return null
            val g = scaleHex(ch[1]) ?: return null
            val b = scaleHex(ch[2]) ?: return null
            return TermColor.Rgb(r, g, b)
        }
        if (spec.startsWith("#")) {
            val hex = spec.substring(1)
            // X11 #-form: 3 (#RGB), 6 (#RRGGBB), or 12 (#RRRRGGGGBBBB) hex digits; other lengths are invalid.
            if (hex.length != 3 && hex.length != 6 && hex.length != 12) return null
            val n = hex.length / 3
            val r = scaleHex(hex.substring(0, n)) ?: return null
            val g = scaleHex(hex.substring(n, 2 * n)) ?: return null
            val b = scaleHex(hex.substring(2 * n, 3 * n)) ?: return null
            return TermColor.Rgb(r, g, b)
        }
        return null
    }

    /** Hex component of 1..4 digits scaled to 0..255 by digit count (`ff`->255, `ffff`->255, `8080`->128). */
    private fun scaleHex(h: String): Int? {
        if (h.isEmpty() || h.length > 4) return null
        val v = h.toIntOrNull(16) ?: return null
        val max = (1 shl (4 * h.length)) - 1
        return (v * 255 + max / 2) / max
    }

    /**
     * OSC 8: `params;URI` — params (e.g. `id=...`) are ignored, the URI is taken after the first
     * `;`. An empty URI closes the current link. The active URI attaches to subsequently printed cells.
     */
    private fun setHyperlink(rest: String) {
        // Length cap: the URI is duplicated onto every printed cell, so a megabyte URI would bloat the grid.
        val uri = rest.substringAfter(';', "").trim().take(MAX_HYPERLINK_LEN).ifEmpty { null }
        // The same link re-opened (tools close and re-open OSC 8 per span) reuses its instance:
        // printed cells are shared by link identity.
        if (uri != null && uri == lastHyperlink) {
            currentHyperlink = lastHyperlink
        } else {
            currentHyperlink = uri
            if (uri != null) lastHyperlink = uri
        }
    }

    /**
     * XTWINOPS (CSI Ps ; Ps ; Ps t). Only the window title stack is supported — 22 (push) and 23
     * (pop); the second parameter selects the target: 0 = icon + window title, 2 = window title
     * (both modeled as the title), 1 = icon name only. In xterm, icon and window title are SEPARATE
     * stacks; icon-only (`;1`) never touches the window stack on push or pop, so such operations are
     * ignored entirely here — the single (window) stack only ever sees balanced `{0,2}` pairs and
     * stays consistent. Other operations (resize/move/geometry queries) are deliberately ignored:
     * they're either irrelevant to an embedded terminal or a fingerprinting leak (xterm disables them
     * by default too).
     */
    fun windowOp(args: CsiParams) {
        if (args.size == 0) return
        val op = args.at(0, 0)
        val target = args.at(1, 0) // absent -> 0 (icon + window)
        if (target != 0 && target != 2) return // icon-only (1) or other -> window title untouched
        when (op) {
            22 -> {
                if (titleStack.size >= MAX_TITLE_STACK) titleStack.removeFirst() // cap against push-without-pop
                titleStack.addLast(title)
            }
            23 -> titleStack.removeLastOrNull()?.let { title = it }
        }
    }
    /**
     * What may stay in a window title: printable, and neither reordering nor invisible.
     *
     * Both halves are needed. [isSafeDisplayChar] drops the bidi controls and the line and paragraph
     * separators — which are not format characters, but end a line wherever the title is drawn — and
     * the format category covers the zero-width set that carries no glyph at all.
     */
    private fun isTitleChar(c: Char): Boolean = isSafeDisplayChar(c) && c.category != CharCategory.FORMAT

    private companion object {
        /** Longest window title kept: far past anything a tab, its tooltip or its close button shows. */
        const val MAX_TITLE_CHARS = 256

        /** OSC 52 text size cap for writing to the system clipboard (anti-flood). */
        const val MAX_CLIPBOARD_LEN = 64 * 1024

        /** OSC 8 URI length cap (the URI is copied into every cell — grid bloat guard). */
        const val MAX_HYPERLINK_LEN = 2048

        /** Window-title stack depth cap (CSI 22 t without a matching 23 t) — bloat guard. */
        const val MAX_TITLE_STACK = 128

        private const val DYNAMIC_FOREGROUND = 10
        private const val DYNAMIC_BACKGROUND = 11
        private const val DYNAMIC_CURSOR = 12

        /** Answers per OSC 4 sequence — every palette index once. */
        private const val MAX_COLOR_REPLIES = 256
        private const val ESC_CHAR = '\u001b'
        private const val BEL_CHAR = '\u0007'
    }
}
