package app.skerry.ui

import app.skerry.shared.ai.local.LlmHostCommandLine
import app.skerry.shared.ai.local.LlmHostMain
import app.skerry.shared.vault.initializeVaultCrypto
import app.skerry.ui.app.RenderBackend
import app.skerry.ui.app.skikoRenderApiFor
import app.skerry.ui.desktop.DisplayScaleReadiness
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

/** Desktop startup order is explicit and independent of window composition. */
internal interface DesktopStartup<P, G : AutoCloseable> {
    fun isInferenceHost(args: Array<String>): Boolean
    fun runInferenceHost(args: Array<String>)
    fun awaitDisplayScale()
    fun initializeCrypto()
    fun loadProfile(): P
    fun applyRendering(profile: P)
    fun buildGraph(profile: P): G
    fun openWindow(profile: P, graph: G)
}

internal fun <P, G : AutoCloseable> runDesktopStartup(args: Array<String>, startup: DesktopStartup<P, G>) {
    // Must precede config directory access, crypto and anything touching AWT/Skia.
    if (startup.isInferenceHost(args)) return startup.runInferenceHost(args)
    startup.awaitDisplayScale()
    startup.initializeCrypto()
    val profile = startup.loadProfile()
    startup.applyRendering(profile)
    startup.buildGraph(profile).use { graph -> startup.openWindow(profile, graph) }
}

internal class DesktopProfile(val dir: Path, val prefs: FilePrefs)

internal class DesktopStartupEnvironment(
    private val window: (DesktopProfile, DesktopGraph) -> Unit,
) : DesktopStartup<DesktopProfile, DesktopGraph> {
    override fun isInferenceHost(args: Array<String>) = LlmHostCommandLine.isHostRun(args)
    override fun runInferenceHost(args: Array<String>) = LlmHostMain.main(args)
    override fun awaitDisplayScale() = DisplayScaleReadiness.awaitDisplayScale()
    override fun initializeCrypto() = runBlocking { initializeVaultCrypto() }
    override fun loadProfile(): DesktopProfile = configDir().let { DesktopProfile(it, FilePrefs(it)) }
    override fun applyRendering(profile: DesktopProfile) {
        val backend = profile.prefs.id("render_backend", RenderBackend.DEFAULT, RenderBackend::fromId)
        val value = skikoRenderApiFor(backend, org.jetbrains.skiko.hostOs) ?: return
        System.setProperty("skiko.renderApi", value)
    }
    override fun buildGraph(profile: DesktopProfile) = DesktopGraph.create(profile.dir, profile.prefs)
    override fun openWindow(profile: DesktopProfile, graph: DesktopGraph) = window(profile, graph)
}

/** Owns resources in acquisition order and releases them once in reverse order. */
internal class DesktopShutdown : AutoCloseable {
    private val closed = AtomicBoolean()
    private val releases = mutableListOf<() -> Unit>()
    private val backgroundStops = mutableListOf<() -> Unit>()

    fun own(release: () -> Unit) {
        check(!closed.get()) { "Desktop already closed" }
        releases += release
    }

    /** Invalidate publishers before releasing the resources they can still mutate. */
    fun stopFirst(release: () -> Unit) {
        check(!closed.get()) { "Desktop already closed" }
        backgroundStops += release
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var failure: Throwable? = null
        (backgroundStops.asReversed() + releases.asReversed()).forEach { release ->
            runCatching(release).exceptionOrNull()?.let { error ->
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        releases.clear()
        backgroundStops.clear()
        failure?.let { throw it }
    }
}
