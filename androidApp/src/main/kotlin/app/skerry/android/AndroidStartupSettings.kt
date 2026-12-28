package app.skerry.android

import app.skerry.shared.io.PrivateConfig
import app.skerry.ui.i18n.UiLanguage
import app.skerry.ui.terminal.DEFAULT_TERMINAL_FONT_SIZE
import app.skerry.ui.terminal.DEFAULT_TERMINAL_SCROLLBACK
import app.skerry.ui.terminal.TERMINAL_FONT_SIZE_RANGE
import app.skerry.ui.terminal.TERMINAL_SCROLLBACK_OPTIONS
import app.skerry.ui.terminal.TerminalCursorStyle
import app.skerry.ui.terminal.TerminalFont
import app.skerry.ui.terminal.TerminalTheme
import app.skerry.ui.terminal.TerminalThemes
import app.skerry.ui.theme.ThemeMode
import app.skerry.ui.vault.AutoLockDuration
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Orders local settings writes and startup reads across Activity recreation. */
internal class AndroidSettingsIo(
    private val processScope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
) {
    private val mutex = Mutex()

    suspend fun <T> load(block: suspend () -> T): T = mutex.withLock {
        withContext(dispatcher) { block() }
    }

    fun write(file: File, value: String) {
        // Take or queue for the lock in callback order, before dispatching to IO. The process
        // scope lets an accepted choice finish even if its Activity is immediately recreated.
        processScope.launch(start = CoroutineStart.UNDISPATCHED) {
            load { runCatching { PrivateConfig.writePrivateFile(file.toPath(), value.toByteArray()) } }
        }
    }

    fun writeFlag(dir: File, flag: FlagFile, enabled: Boolean) {
        write(File(dir, flag.name), enabled.toString())
    }

    fun writeCollapsedGroups(dir: File, groups: Set<String>) {
        // Names containing newlines can't be stored one-per-line.
        val snapshot = groups.filterNot { it.contains('\n') || it.contains('\r') }.joinToString("\n")
        write(File(dir, "collapsed_groups"), snapshot)
    }

    fun resetAfterFactoryWipe(dir: File) {
        write(File(dir, "terminal_font"), TerminalFont.DEFAULT.id)
        write(File(dir, "terminal_font_size"), DEFAULT_TERMINAL_FONT_SIZE.toString())
        write(File(dir, "terminal_scrollback"), DEFAULT_TERMINAL_SCROLLBACK.toString())
        write(File(dir, "terminal_cursor_style"), TerminalCursorStyle.DEFAULT.id)
        write(File(dir, "terminal_theme"), TerminalThemes.DEFAULT.id)
        write(File(dir, "app_theme"), ThemeMode.DEFAULT.id)
        writeFlag(dir, FLAG_CLIPBOARD_WRITE, false)
        writeFlag(dir, FLAG_REPORT_TEAM_SESSIONS, true)
        writeFlag(dir, FLAG_PROD_WARNINGS, false)
        writeFlag(dir, FLAG_HIDE_SYSTEM_BARS, false)
        write(File(dir, "ui_language"), UiLanguage.DEFAULT.id)
        write(File(dir, "auto_lock"), AutoLockDuration.DEFAULT.id)
        writeFlag(dir, FLAG_LOCK_ON_BACKGROUND, true)
    }
}

/** Transport consent changes synchronously, including while its disk write is queued. */
internal class AndroidJumpShellPreference(private val io: AndroidSettingsIo) {
    private val current = AtomicReference<Boolean?>(null)

    fun initialize(enabled: Boolean) {
        current.compareAndSet(null, enabled)
    }

    fun isEnabled(): Boolean = current.get() == true

    fun set(dir: File, enabled: Boolean) {
        current.set(enabled)
        io.writeFlag(dir, FLAG_JUMP_VIA_SHELL_OFFERED, enabled)
    }
}

/** Values used to seed the UI before it can expose or persist any settings. */
internal class AndroidStartupSettings private constructor(dir: File) {
    val collapsedGroups: Set<String> = runCatching {
        File(dir, "collapsed_groups").readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())
    val terminalFont: TerminalFont = TerminalFont.fromId(readText(dir, "terminal_font"))
    val terminalFontSize: Int = readText(dir, "terminal_font_size")?.toIntOrNull()
        ?.takeIf { it in TERMINAL_FONT_SIZE_RANGE } ?: DEFAULT_TERMINAL_FONT_SIZE
    val terminalScrollback: Int = readText(dir, "terminal_scrollback")?.toIntOrNull()
        ?.takeIf { it in TERMINAL_SCROLLBACK_OPTIONS } ?: DEFAULT_TERMINAL_SCROLLBACK
    val terminalCursorStyle: TerminalCursorStyle =
        TerminalCursorStyle.fromId(readText(dir, "terminal_cursor_style"))
    val terminalTheme: TerminalTheme =
        readText(dir, "terminal_theme")?.let { TerminalThemes.fromId(it) } ?: TerminalThemes.DEFAULT
    val themeMode: ThemeMode = readText(dir, "app_theme")?.let { ThemeMode.fromId(it) } ?: ThemeMode.DEFAULT
    val uiLanguage: UiLanguage = UiLanguage.fromId(readText(dir, "ui_language"))
    val autoLock: AutoLockDuration = AutoLockDuration.fromId(readText(dir, "auto_lock"))
    val allowServerClipboardWrite = FLAG_CLIPBOARD_WRITE.read(dir)
    val offerSudoPassword = FLAG_OFFER_SUDO_PASSWORD.read(dir)
    val securityKeysEnabled = FLAG_SECURITY_KEYS.read(dir)
    val jumpViaShellOffered = FLAG_JUMP_VIA_SHELL_OFFERED.read(dir)
    val reportTeamSessions = FLAG_REPORT_TEAM_SESSIONS.read(dir)
    val terminalAutoFit = FLAG_TERMINAL_AUTO_FIT.read(dir)
    val openFilePathsInSftp = FLAG_OPEN_FILE_PATHS.read(dir)
    val highlightCommandLine = FLAG_HIGHLIGHT_INPUT.read(dir)
    val highlightOutput = FLAG_HIGHLIGHT_OUTPUT.read(dir)
    val confirmProductionWarnings = FLAG_PROD_WARNINGS.read(dir)
    val hideSessionSystemBars = FLAG_HIDE_SYSTEM_BARS.read(dir)
    val lockOnBackground = FLAG_LOCK_ON_BACKGROUND.read(dir)
    val customTerminalTheme = FLAG_CUSTOM_TERMINAL_THEME.read(dir)

    companion object {
        fun read(dir: File): AndroidStartupSettings = AndroidStartupSettings(dir)

        private fun readText(dir: File, name: String): String? =
            runCatching { File(dir, name).readText().trim() }.getOrNull()
    }
}
