package app.skerry.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import app.skerry.shared.securitykey.AndroidSecurityKeyService
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.app.MobileDesignState
import app.skerry.ui.app.MobileRoute
import app.skerry.ui.i18n.AppLocaleProvider
import app.skerry.ui.i18n.UiLanguage
import app.skerry.ui.mobile.MobileDesignApp
import app.skerry.ui.secure.WindowBridge
import app.skerry.ui.session.SessionsController
import app.skerry.ui.sftp.SafBridge
import app.skerry.ui.sync.SyncCoordinator
import app.skerry.ui.terminal.TerminalSessionPrefs
import app.skerry.ui.theme.SkerryTheme
import app.skerry.ui.theme.isDark
import app.skerry.ui.vault.AndroidLockContext
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Android entry point. [FragmentActivity] (not `ComponentActivity`) is required by
 * `androidx.biometric.BiometricPrompt`. Owns Android lifecycle setup and publishes the startup graph.
 */
class MainActivity : FragmentActivity() {

    // Tunnel manager scope, tied to Activity lifetime. Cancelled in onDestroy so a recreate (rotation)
    // doesn't leave the old polling scope orphaned; active tunnels are dropped in that case.
    private var tunnelScope: CoroutineScope? = null

    private val securityKeysEnabled = java.util.concurrent.atomic.AtomicBoolean(false)

    private val activitySecurityKeys by lazy { AndroidSecurityKeyService(this) }

    private class Startup(
        val dir: File,
        val settings: AndroidStartupSettings,
        val graph: AndroidAppGraph,
    )

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        routeSessionTap(intent)
    }

    override fun onDestroy() {
        tunnelScope?.cancel()
        tunnelScope = null
        // Drop the process-scoped hook only if it is still ours: on a recreation the new Activity's
        // onCreate has already replaced it, and clearing here would disarm the live one.
        KeepAliveRuntime.detach(firstSessionHook)
        activitySync?.close()
        activitySync = null
        // Same identity rule for the dependency slice: swap ours for a teams-less copy, so the
        // coordinator's lifecycleScope closures don't pin this destroyed Activity. Transport/vault
        // hold only application-scoped state; sessions opened before the next launch simply skip
        // the Teams activity report.
        val published = publishedDeps
        if (published != null && KeepAliveRuntime.deps === published) {
            KeepAliveRuntime.deps = KeepAliveRuntime.GraphDeps(
                published.transport, published.vncTransport, published.rdpTransport, published.vault, teams = null,
            )
        }
        publishedDeps = null
        super.onDestroy()
    }

    /**
     * A per-session notification tap carries the session id — remember it for the UI to activate.
     * Honoured only with the per-process nonce from our own PendingIntents: MainActivity is the
     * exported launcher, and a foreign intent must not be able to steer the active terminal.
     */
    private fun routeSessionTap(intent: Intent?) {
        if (intent?.getStringExtra(SessionKeepAliveService.EXTRA_TAP_NONCE) != SessionKeepAliveService.tapNonce) return
        intent.getStringExtra(SessionKeepAliveService.EXTRA_SESSION_ID)
            ?.let { KeepAliveRuntime.pendingSessionId = it }
    }

    // Launcher registered once (ActivityResult API requires registration before STARTED); the actual
    // request is deferred to the first session open via [requestNotificationPermissionIfNeeded].
    private val requestNotifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private var notificationPermissionAsked = false

    // This Activity's instance of the process-scoped first-session hook, kept to recognise it in
    // onDestroy (see there).
    private val firstSessionHook = { requestNotificationPermissionIfNeeded() }
    private var activitySync: SyncCoordinator? = null

    // The dependency slice this Activity published to KeepAliveRuntime, to recognise it in
    // onDestroy: the TeamsCoordinator owns callbacks scoped to this Activity, and a
    // process singleton must not pin a destroyed Activity while the foreground service keeps the
    // process alive for hours.
    private var publishedDeps: KeepAliveRuntime.GraphDeps? = null

    /** Android 13+ runtime permission for the keep-alive notification; asked once, lazily. */
    private fun requestNotificationPermissionIfNeeded() {
        if (notificationPermissionAsked) return
        notificationPermissionAsked = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Window handed to WindowBridge so the shared UI can toggle FLAG_SECURE on screens with
        // secrets (vault, master password entry); see SecureScreen. Weak reference, no Activity leak.
        WindowBridge.install(window)

        // Session keep-alive: while any session is open, run the foreground service so backgrounding
        // the app doesn't freeze the connection (Android only; desktop injects no bridge). The
        // bridge is process-scoped and created ONCE — an instance per Activity would forget sessions
        // started before a recreation and never stop the service. Only the notification-permission
        // hook is per-Activity (requested lazily on the FIRST session open, marshalled to the main
        // thread — bridge calls arrive on coroutine workers); cleared in onDestroy.
        KeepAliveRuntime.attach(application, firstSessionHook)

        // Context for keyguard checks: auto-lock on background should trigger only when the device is
        // actually locked, not when a system picker is open (see deviceMandatesAutoLock).
        AndroidLockContext.appContext = applicationContext

        // Context for USB-OTG serial: the static SerialSystem reads it from here (enumerate + permission).
        app.skerry.shared.serial.SerialUsbBridge.install(applicationContext)

        registerSafPickers()

        // Record the launch tap before suspension so a newer onNewIntent can replace it.
        routeSessionTap(intent)
        // Install the Compose host during onCreate for view-state restoration. The real UI
        // mounts only after crypto, preferences and the keep-alive graph are ready.
        val ready = mutableStateOf<Startup?>(null)
        installContent(ready)
        startGraph(ready)
    }

    private fun registerSafPickers() {
        // SFTP SAF pickers: launchers are registered in onCreate (ActivityResult API requires
        // registration before STARTED) and handed to SafBridge as launch lambdas so the shared UI code
        // stays Activity-independent. octet-stream for every created document — SAF keeps the caller's
        // extension only when it maps back to the requested MIME, and neither `.pem` nor `.cast` maps
        // to text/plain, so a text launcher would file an exported key as `id_ed25519.pem.txt`.
        // "*/*" for any upload.
        val createDocument = registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream"),
        ) { uri -> SafBridge.onCreateResult(uri) }
        val openDocument = registerForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri -> SafBridge.onOpenResult(uri) }
        SafBridge.install(
            applicationContext,
            launchCreate = { name -> createDocument.launch(name) },
            launchOpen = { openDocument.launch(arrayOf("*/*")) },
        )
    }

    private fun startGraph(ready: MutableState<Startup?>) {
        val platform = AndroidGraphPlatform(
            context = applicationContext,
            activity = WeakReference(this),
            lifecycleScope = lifecycleScope,
            securityKeys = ActivitySecurityKeys(activitySecurityKeys),
            securityKeysEnabled = securityKeysEnabled::get,
            jumpShellEnabled = jumpShellPreference::isEnabled,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        tunnelScope = scope
        lifecycleScope.launch {
            // Track the coordinator as soon as it exists: cancellation can discard the result of
            // the IO hop after construction, before onDestroy has a published graph to close.
            var startingSync: SyncCoordinator? = null
            try {
                val startup = settingsIo.load {
                    initializeVaultCrypto()
                    val dir = filesDir
                    val settings = AndroidStartupSettings.read(dir)
                    currentCoroutineContext().ensureActive()
                    securityKeysEnabled.set(settings.securityKeysEnabled)
                    jumpShellPreference.initialize(settings.jumpViaShellOffered)
                    val graph = buildAndroidGraph(dir, platform, scope, settingsIo) {
                        startingSync = it
                    }
                    Startup(dir, settings, graph)
                }
                activitySync = startingSync
                startingSync = null
                publishStartup(startup)
                ready.value = startup
            } finally {
                startingSync?.close()
            }
        }
    }

    private fun publishStartup(startup: Startup) {
        val settings = startup.settings
        val deps = startup.graph.deps
        KeepAliveRuntime.terminalPrefs = TerminalSessionPrefs(
            settings.terminalScrollback,
            settings.terminalCursorStyle,
            clipboardWriteEnabled = settings.allowServerClipboardWrite,
            sudoPasswordEnabled = settings.offerSudoPassword,
        )
        // Publish this Activity's graph before creating the sessions controller. Reconnects use
        // the current vault via that graph. The controller survives Activity recreation and
        // consumes notification taps through pendingSessionId.
        publishedDeps = deps.transport?.let {
            KeepAliveRuntime.GraphDeps(it, deps.vncTransport, deps.rdpTransport, deps.vault, deps.teams)
        }
        KeepAliveRuntime.deps = publishedDeps
        if (publishedDeps != null) KeepAliveRuntime.sessionsController()
    }

    private fun installContent(ready: State<Startup?>) {
        setContent {
            val startup = ready.value ?: return@setContent
            StartupContent(startup)
        }
    }

    @Composable
    private fun StartupContent(startup: Startup) {
        val graph = startup.graph
        val deps = graph.deps
        val sessions = if (deps.transport != null) KeepAliveRuntime.sessions else null
        // Keep locale above the app so a preference change recomposes its resources.
        val currentUiLanguage = remember { mutableStateOf(startup.settings.uiLanguage) }
        val designState = remember { createDesignState(startup.dir, startup.settings, currentUiLanguage) }
        SyncSystemBarContrast(designState)
        AppLocaleProvider(currentUiLanguage.value) {
            SkerryTheme(mode = designState.themeMode) {
                SessionEffects(designState, sessions)
                MobileDesignApp(
                    deps,
                    keyboardInteractive = graph.keyboardInteractive,
                    hostTrust = graph.hostTrust,
                    state = designState,
                    sessions = sessions,
                    onVaultReset = graph.onVaultReset,
                    onVaultUnlocked = graph.onVaultUnlocked,
                )
            }
        }
    }

    private fun createDesignState(
        dir: File,
        settings: AndroidStartupSettings,
        currentUiLanguage: MutableState<UiLanguage>,
    ): MobileDesignState = MobileDesignState(
        initialCollapsedGroups = settings.collapsedGroups,
        onCollapsedGroupsChange = { settingsIo.writeCollapsedGroups(dir, it) },
        initialTerminalFont = settings.terminalFont,
        onTerminalFontChange = { settingsIo.write(File(dir, "terminal_font"), it.id) },
        initialTerminalFontSize = settings.terminalFontSize,
        onTerminalFontSizeChange = { settingsIo.write(File(dir, "terminal_font_size"), it.toString()) },
        initialAllowServerClipboardWrite = settings.allowServerClipboardWrite,
        onAllowServerClipboardWriteChange = { settingsIo.writeFlag(dir, FLAG_CLIPBOARD_WRITE, it) },
        initialOfferSudoPassword = settings.offerSudoPassword,
        onOfferSudoPasswordChange = { settingsIo.writeFlag(dir, FLAG_OFFER_SUDO_PASSWORD, it) },
        initialSecurityKeysEnabled = settings.securityKeysEnabled,
        onSecurityKeysEnabledChange = {
            securityKeysEnabled.set(it)
            settingsIo.writeFlag(dir, FLAG_SECURITY_KEYS, it)
        },
        initialJumpViaShellOffered = jumpShellPreference.isEnabled(),
        onJumpViaShellOfferedChange = { jumpShellPreference.set(dir, it) },
        initialReportTeamSessions = settings.reportTeamSessions,
        onReportTeamSessionsChange = { settingsIo.writeFlag(dir, FLAG_REPORT_TEAM_SESSIONS, it) },
        initialTerminalAutoFit = settings.terminalAutoFit,
        onTerminalAutoFitChange = { settingsIo.writeFlag(dir, FLAG_TERMINAL_AUTO_FIT, it) },
        initialOpenFilePathsInSftp = settings.openFilePathsInSftp,
        onOpenFilePathsInSftpChange = { settingsIo.writeFlag(dir, FLAG_OPEN_FILE_PATHS, it) },
        initialHighlightCommandLine = settings.highlightCommandLine,
        onHighlightCommandLineChange = { settingsIo.writeFlag(dir, FLAG_HIGHLIGHT_INPUT, it) },
        initialHighlightOutput = settings.highlightOutput,
        onHighlightOutputChange = { settingsIo.writeFlag(dir, FLAG_HIGHLIGHT_OUTPUT, it) },
        initialConfirmProductionWarnings = settings.confirmProductionWarnings,
        onConfirmProductionWarningsChange = { settingsIo.writeFlag(dir, FLAG_PROD_WARNINGS, it) },
        initialHideSessionSystemBars = settings.hideSessionSystemBars,
        onHideSessionSystemBarsChange = { settingsIo.writeFlag(dir, FLAG_HIDE_SYSTEM_BARS, it) },
        initialUiLanguage = currentUiLanguage.value,
        onUiLanguageChange = { currentUiLanguage.value = it; settingsIo.write(File(dir, "ui_language"), it.id) },
        initialAutoLock = settings.autoLock,
        onAutoLockChange = { settingsIo.write(File(dir, "auto_lock"), it.id) },
        initialLockOnBackground = settings.lockOnBackground,
        onLockOnBackgroundChange = { settingsIo.writeFlag(dir, FLAG_LOCK_ON_BACKGROUND, it) },
        initialTerminalScrollback = settings.terminalScrollback,
        onTerminalScrollbackChange = { settingsIo.write(File(dir, "terminal_scrollback"), it.toString()) },
        initialTerminalCursorStyle = settings.terminalCursorStyle,
        onTerminalCursorStyleChange = { settingsIo.write(File(dir, "terminal_cursor_style"), it.id) },
        initialTerminalTheme = settings.terminalTheme,
        onTerminalThemeChange = { settingsIo.write(File(dir, "terminal_theme"), it.id) },
        initialCustomTerminalTheme = settings.customTerminalTheme,
        onCustomTerminalThemeChange = { settingsIo.writeFlag(dir, FLAG_CUSTOM_TERMINAL_THEME, it) },
        initialThemeMode = settings.themeMode,
        onThemeModeChange = { settingsIo.write(File(dir, "app_theme"), it.id) },
    )

    @Composable
    private fun SyncSystemBarContrast(designState: MobileDesignState) {
        // System-bar icon contrast follows the APP theme, not the OS: edge-to-edge draws the
        // app's background behind the bars, so a light app theme needs dark icons even when
        // the OS itself is in dark mode (enableEdgeToEdge alone keys off the OS uiMode).
        val appDark = designState.themeMode.isDark(isSystemInDarkTheme())
        LaunchedEffect(appDark) {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !appDark
                isAppearanceLightNavigationBars = !appDark
            }
        }
    }

    @Composable
    private fun SessionEffects(designState: MobileDesignState, keepAliveSessions: SessionsController?) {
        // Terminal prefs are read at connect time; keep the process-scoped controller
        // pointed at the live settings (it outlives this composition). A VALUE snapshot,
        // not a closure — a closure over designState would retain this Activity after
        // destruction for the process lifetime.
        LaunchedEffect(
            designState.terminalScrollback,
            designState.terminalCursorStyle,
            designState.allowServerClipboardWrite,
            designState.offerSudoPassword,
        ) {
            KeepAliveRuntime.terminalPrefs = TerminalSessionPrefs(
                designState.terminalScrollback,
                designState.terminalCursorStyle,
                clipboardWriteEnabled = designState.allowServerClipboardWrite,
                sudoPasswordEnabled = designState.offerSudoPassword,
            )
        }
        // A per-session notification tap: activate the tapped terminal AND navigate to
        // its screen. activate() alone switches the internal active tab but leaves the
        // user on whatever screen was up (Hosts) — the Sessions list does both steps, so
        // a notification tap must too. Notifications are keyed by PANE id (a split pane
        // has its own), so the lookup matches panes, not tab ids. Cleared
        // unconditionally — a stale id (session already closed) must not wedge the state.
        LaunchedEffect(KeepAliveRuntime.pendingSessionId) {
            val target = KeepAliveRuntime.pendingSessionId
            if (target != null) {
                val sessions = keepAliveSessions
                val tab = sessions?.tabHolding(target)
                if (tab != null) {
                    sessions.activate(tab.id)
                    sessions.focusPane(tab.id, target)
                    // Keep-alive covers terminal sessions only (VNC/RDP tabs never get
                    // a notification), so the destination is always the terminal.
                    designState.push(MobileRoute.Terminal)
                }
                KeepAliveRuntime.pendingSessionId = null
            }
        }
    }

    private companion object {
        val settingsIo = AndroidSettingsIo(KeepAliveRuntime.scope, Dispatchers.IO)
        val jumpShellPreference = AndroidJumpShellPreference(settingsIo)
    }
}
