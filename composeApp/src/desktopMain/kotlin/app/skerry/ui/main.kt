package app.skerry.ui

import app.skerry.ui.app.DesktopSettingsState
import app.skerry.ui.app.RenderBackend
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.skerry_icon
import org.jetbrains.compose.resources.painterResource
import androidx.compose.ui.window.rememberWindowState
import app.skerry.ui.desktop.SkerryWindowFrame
import app.skerry.ui.desktop.optimalWindowSize
import app.skerry.ui.desktop.rememberSkerryWindowChrome
import java.awt.GraphicsEnvironment
import app.skerry.ui.app.CustomGroup
import app.skerry.ui.host.HostSection
import app.skerry.ui.i18n.AppLocaleProvider
import app.skerry.ui.i18n.UiLanguage
import app.skerry.ui.terminal.DEFAULT_TERMINAL_LETTER_SPACING
import app.skerry.ui.terminal.DEFAULT_TERMINAL_LINE_HEIGHT
import app.skerry.ui.terminal.clampTerminalLetterSpacing
import app.skerry.ui.terminal.clampTerminalLineHeight
import app.skerry.ui.terminal.TerminalCursorStyle
import app.skerry.ui.terminal.TerminalFont
import app.skerry.ui.terminal.TerminalThemes
import app.skerry.ui.vault.AutoLockDuration
import app.skerry.ui.app.HostClickConnectMode

fun main(args: Array<String>) {
    runDesktopStartup(args, DesktopStartupEnvironment(::openDesktopWindow))
}

private fun openDesktopWindow(profile: DesktopProfile, graph: DesktopGraph) {
    application(exitProcessOnExit = false) {
        DesktopWindow(profile, graph, ::exitApplication)
    }
}

@androidx.compose.runtime.Composable
private fun DesktopWindow(profile: DesktopProfile, graph: DesktopGraph, onClose: () -> Unit) {
    val prefs = profile.prefs
    val deps = graph.deps
    val workspaceLayout = graph.workspaceLayout
    // Window size is fit to the available screen area (excluding the taskbar): ~90% of the
    // screen within MIN_WINDOW..MAX_WINDOW, never larger than the screen itself.
    // maximumWindowBounds accounts for OS panels.
    // The UI language lives at the root: the locale provider above the theme must react to
    // changes from settings and recompose the whole tree. onUiLanguageChange (from
    // DesktopDesignState) updates this state and persists it; DesktopDesignState keeps a copy
    // for the dropdown display.
    val currentUiLanguage = remember { mutableStateOf(prefs.id("ui_language", UiLanguage.DEFAULT, UiLanguage::fromId)) }
    // App theme: held above SkerryTheme so a change from Settings recomposes the whole tree with
    // the new palette. onThemeModeChange (from DesktopDesignState) updates this state and persists.
    val currentThemeMode = remember { mutableStateOf(prefs.id("app_theme", app.skerry.ui.theme.ThemeMode.DEFAULT, app.skerry.ui.theme.ThemeMode::fromId)) }
    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    val screenSize = DpSize(screen.width.dp, screen.height.dp)
    val windowState = rememberWindowState(
        size = optimalWindowSize(screenSize),
        position = WindowPosition(Alignment.Center),
    )
    val appIcon = painterResource(Res.drawable.skerry_icon)
    Window(
        onCloseRequest = onClose,
        state = windowState,
        title = "Skerry",
        icon = appIcon,
        // The OS titlebar looks different on every system and never matches the app palette:
        // the app draws its own chrome (drag/buttons — WindowChrome, resize — SkerryWindowFrame).
        undecorated = true,
    ) {
      val windowChrome = rememberSkerryWindowChrome(windowState, onClose)
      // The frame owns the whole resize contract of the undecorated window, the minimum size included.
      SkerryWindowFrame(windowState, screenSize) {
        // Live vault + hosts + sessions + known-hosts are wired up: chrome is behind the master
        // password gate, clicking a host opens a live SSH terminal in a tab (transport+identities
        // from `deps`), and the known-hosts manager runs over its own stores (knownHosts from `deps`).
        AppLocaleProvider(currentUiLanguage.value) {
          app.skerry.ui.theme.SkerryTheme(mode = currentThemeMode.value) {
            app.skerry.ui.desktop.DesktopDesignApp(
                keyboardInteractive = graph.keyboardInteractive,
                securityKeyService = graph.deps.securityKeyService,
                agentPrompts = graph.deps.agentPrompts,
                securityKeyPrompts = graph.deps.securityKeyPrompts,
                hostTrust = graph.hostTrust,
                sessionShare = graph.deps.sessionShare,
                sharedSessions = graph.deps.sharedSessions,
                initialCollapsedGroups = prefs.lines("collapsed_groups").toSet(),
                onCollapsedGroupsChange = { prefs.setLines("collapsed_groups", it.toList()) },
                initialRecentHostIds = prefs.lines("recent_connections"),
                onRecentHostIdsChange = { prefs.setLines("recent_connections", it) },
                // Empty folders sync via the vault: starts empty (vault is locked), reads through
                // customGroupsProvider after unlock, writes changes to the layout record.
                initialCustomGroups = emptyList(),
                onCustomGroupsChange = { groups ->
                    workspaceLayout.updateGroups(
                        groups = groups.filter { it.section == HostSection.Terminal }.map { it.name },
                        remoteDesktopGroups = groups.filter { it.section == HostSection.RemoteDesktops }.map { it.name },
                    )
                },
                customGroupsProvider = {
                    workspaceLayout.read().let { layout ->
                        layout.groups.map { CustomGroup(it, HostSection.Terminal) } +
                            layout.remoteDesktopGroups.map { CustomGroup(it, HostSection.RemoteDesktops) }
                    }
                },
                initialSftpShowHidden = prefs.bool("sftp_show_hidden", true),
                onSftpShowHiddenChange = { prefs.set("sftp_show_hidden", it) },
                initialSftpShowModified = prefs.bool("sftp_show_modified", true),
                onSftpShowModifiedChange = { prefs.set("sftp_show_modified", it) },
                initialSftpShowPermissions = prefs.bool("sftp_show_permissions", false),
                onSftpShowPermissionsChange = { prefs.set("sftp_show_permissions", it) },
                // remember: DesktopDesignState keeps the first instance, so rebuilding this on
                // every recomposition would only re-read prefs and throw the result away.
                settings = remember {
                    DesktopSettingsState(
                        initialTerminalFont = prefs.id("terminal_font", TerminalFont.DEFAULT, TerminalFont::fromId),
                        onTerminalFontChange = { prefs.set("terminal_font", it.id) },
                        initialTerminalFontSize = readTerminalFontSize(prefs),
                        onTerminalFontSizeChange = { prefs.set("terminal_font_size", it) },
                        initialTerminalLineHeight = clampTerminalLineHeight(prefs.id("terminal_line_height", DEFAULT_TERMINAL_LINE_HEIGHT) { it.toFloat() }),
                        onTerminalLineHeightChange = { prefs.set("terminal_line_height", it.toString()) },
                        initialTerminalLetterSpacing = clampTerminalLetterSpacing(prefs.id("terminal_letter_spacing", DEFAULT_TERMINAL_LETTER_SPACING) { it.toFloat() }),
                        onTerminalLetterSpacingChange = { prefs.set("terminal_letter_spacing", it.toString()) },
                        initialTerminalTheme = prefs.id("terminal_theme", TerminalThemes.DEFAULT, TerminalThemes::fromId),
                        onTerminalThemeChange = { prefs.set("terminal_theme", it.id) },
                        initialCustomTerminalTheme = prefs.bool("custom_terminal_theme", false),
                        onCustomTerminalThemeChange = { prefs.set("custom_terminal_theme", it) },
                        initialThemeMode = currentThemeMode.value,
                        onThemeModeChange = { prefs.set("app_theme", it.id); currentThemeMode.value = it },
                        initialRenderBackend = prefs.id("render_backend", RenderBackend.DEFAULT, RenderBackend::fromId),
                        onRenderBackendChange = { prefs.set("render_backend", it.id) },
                        initialLocalShellPath = prefs.id("local_shell_path", "") { it },
                        onLocalShellPathChange = { prefs.set("local_shell_path", it) },
                        initialUiLanguage = currentUiLanguage.value,
                        onUiLanguageChange = { currentUiLanguage.value = it; prefs.set("ui_language", it.id) },
                        initialTerminalScrollback = readTerminalScrollback(prefs),
                        onTerminalScrollbackChange = { prefs.set("terminal_scrollback", it) },
                        initialTerminalCursorStyle = prefs.id("terminal_cursor_style", TerminalCursorStyle.DEFAULT, TerminalCursorStyle::fromId),
                        onTerminalCursorStyleChange = { prefs.set("terminal_cursor_style", it.id) },
                        initialShowTerminalTitleOnTabs = prefs.bool("terminal_show_title", false),
                        onShowTerminalTitleOnTabsChange = { prefs.set("terminal_show_title", it) },
                        initialHostClickConnectMode = prefs.id("host_click_connect", HostClickConnectMode.DEFAULT, HostClickConnectMode::fromId),
                        onHostClickConnectModeChange = { prefs.set("host_click_connect", it.id) },
                        initialAllowServerClipboardWrite = prefs.bool("terminal_clipboard_write", false),
                        onAllowServerClipboardWriteChange = { prefs.set("terminal_clipboard_write", it) },
                        initialOfferSudoPassword = prefs.bool("terminal_sudo_password", false),
                        onOfferSudoPasswordChange = { prefs.set("terminal_sudo_password", it) },
                        initialJumpViaShellOffered = prefs.bool(JUMP_SHELL_PREF, false),
                        onJumpViaShellOfferedChange = { prefs.set(JUMP_SHELL_PREF, it) },
                        initialSecurityKeysEnabled = prefs.bool(SECURITY_KEYS_PREF, false),
                        onSecurityKeysEnabledChange = { prefs.set(SECURITY_KEYS_PREF, it) },
                        initialTrustedDeviceOffered = prefs.bool(TRUSTED_DEVICE_PREF, false),
                        onTrustedDeviceOfferedChange = { prefs.set(TRUSTED_DEVICE_PREF, it) },
                        initialReportTeamSessions = prefs.bool("teams_report_sessions", true),
                        onReportTeamSessionsChange = { prefs.set("teams_report_sessions", it) },
                        initialOpenFilePathsInSftp = prefs.bool("terminal_open_paths", true),
                        onOpenFilePathsInSftpChange = { prefs.set("terminal_open_paths", it) },
                        initialHighlightCommandLine = prefs.bool("terminal_highlight_input", true),
                        onHighlightCommandLineChange = { prefs.set("terminal_highlight_input", it) },
                        initialHighlightOutput = prefs.bool("terminal_highlight_output", false),
                        onHighlightOutputChange = { prefs.set("terminal_highlight_output", it) },
                        initialConfirmProductionWarnings = prefs.bool("terminal_prod_warnings", false),
                        onConfirmProductionWarningsChange = { prefs.set("terminal_prod_warnings", it) },
                        initialAutoLock = prefs.id("auto_lock", AutoLockDuration.DEFAULT, AutoLockDuration::fromId),
                        onAutoLockChange = { prefs.set("auto_lock", it.id) },
                        initialLockOnBackground = prefs.bool("lock_on_background", true),
                        onLockOnBackgroundChange = { prefs.set("lock_on_background", it) },
                        initialShowRecent = prefs.bool("recent_show", true),
                        onShowRecentChange = { prefs.set("recent_show", it) },
                        initialRecentLimit = prefs.int("recent_limit", DesktopSettingsState.MAX_RECENT_HOSTS),
                        onRecentLimitChange = { prefs.set("recent_limit", it) },
                        )
                },
                vault = deps.vault,
                biometrics = deps.biometrics,
                securityLog = graph.securityLog,
                hosts = deps.hosts,
                transport = deps.transport,
                vncTransport = graph.vncTransport,
                rdpTransport = graph.rdpTransport,
                audioOutputs = deps.audioOutputs,
                testTransport = graph.probeTransport,
                credentials = deps.credentials,
                knownHosts = deps.knownHosts,
                trustedCas = deps.trustedCas,
                keyGenerator = deps.keyGenerator,
                certificateInspector = deps.certificateInspector,
                secretFiles = deps.secretFiles,
                tunnels = deps.tunnels,
                jumpHosts = deps.jumpHosts,
                snippets = deps.snippets,
                runbooks = deps.runbooks,
                runbookRunner = deps.runbookRunner,
                runbookHistory = deps.runbookHistory,
                sync = deps.sync,
                teams = deps.teams,
                ai = graph.ai,
                updates = graph.updates,
                onVaultUnlocked = graph.onVaultUnlocked,
                onVaultReset = graph.onVaultReset,
                windowChrome = windowChrome,
            )
          }
        }
      }
    }
}
