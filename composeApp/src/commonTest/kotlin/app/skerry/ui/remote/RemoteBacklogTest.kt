package app.skerry.ui.remote

import app.skerry.shared.graphics.RemoteKeyEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class RemoteBacklogTest {
    @Test
    fun anEdgeFloodDuringAStalledWriteEndsTheSession() = runTest {
        val gate = CompletableDeferred<Unit>()
        val peer = object : FakeRemoteDesktop() {
            override suspend fun sendKey(event: RemoteKeyEvent, down: Boolean) {
                super.sendKey(event, down)
                gate.await()
            }
        }
        val screen = RemoteDesktopScreenState(peer, backgroundScope)
        val key = RemoteKeyEvent(scancode = 30)
        screen.onKey(key, true)
        testScheduler.runCurrent()
        repeat(2_000) { screen.onKey(key, it % 2 != 0) }
        assertEquals(false, assertNotNull(screen.close.value).cleanExit)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf(key to true), peer.keys)
        val replacement = FakeRemoteDesktop()
        RemoteDesktopScreenState(replacement, backgroundScope).onKey(key, false)
        testScheduler.runCurrent()
        assertEquals(listOf(key to false), replacement.keys)
    }
}
