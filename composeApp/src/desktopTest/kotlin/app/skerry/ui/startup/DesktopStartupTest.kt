package app.skerry.ui.startup

import app.skerry.shared.ai.local.LlmHostCommandLine
import app.skerry.ui.DesktopShutdown
import app.skerry.ui.DesktopStartup
import app.skerry.ui.runDesktopStartup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class DesktopStartupTest {
    @Test
    fun inferenceHostDoesNotInitializeDesktopOrVault() {
        val startup = RecordingStartup()
        runDesktopStartup(arrayOf("--llm-host"), startup)
        assertEquals(listOf("host"), startup.events)
    }

    @Test
    fun initializationPrecedesTheOnlyGraphAndWindow() {
        val startup = RecordingStartup()
        runDesktopStartup(emptyArray(), startup)
        assertEquals(listOf("scale", "crypto", "profile", "render", "graph", "window", "close"), startup.events)
        assertSame(startup.graph, startup.openedGraph)
    }

    @Test
    fun windowFailureStillClosesOwnedGraph() {
        val startup = RecordingStartup(failWindow = true)
        assertFailsWith<IllegalStateException> { runDesktopStartup(emptyArray(), startup) }
        assertEquals("close", startup.events.last())
        assertEquals(1, startup.events.count { it == "close" })
    }

    @Test
    fun shutdownReleasesEveryOwnerOnceEvenAfterFailure() {
        val events = mutableListOf<String>()
        val shutdown = DesktopShutdown()
        shutdown.own { events += "scope" }
        shutdown.own { events += "sync"; error("close failed") }
        shutdown.own { events += "runtime" }
        shutdown.stopFirst { events += "invalidate" }
        assertFailsWith<IllegalStateException> { shutdown.close() }
        shutdown.close()
        assertEquals(listOf("invalidate", "runtime", "sync", "scope"), events)
    }

    private class RecordingStartup(private val failWindow: Boolean = false) : DesktopStartup<String, AutoCloseable> {
        val events = mutableListOf<String>()
        val graph = AutoCloseable { events += "close" }
        var openedGraph: AutoCloseable? = null
        override fun isInferenceHost(args: Array<String>) = LlmHostCommandLine.isHostRun(args)
        override fun runInferenceHost(args: Array<String>) { events += "host" }
        override fun awaitDisplayScale() { events += "scale" }
        override fun initializeCrypto() { events += "crypto" }
        override fun loadProfile(): String = "profile".also { events += it }
        override fun applyRendering(profile: String) { events += "render" }
        override fun buildGraph(profile: String): AutoCloseable = graph.also { events += "graph" }
        override fun openWindow(profile: String, graph: AutoCloseable) {
            openedGraph = graph
            events += "window"
            if (failWindow) error("window failed")
        }
    }
}
