package app.skerry.ui.remote

import app.skerry.shared.graphics.RemoteKeyEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RemoteMoveBudgetTest {
    @Test
    fun stalledMovesKeepOnlyTheLatestPositionBetweenEdges() = runTest {
        val gate = CompletableDeferred<Unit>()
        val peer = object : FakeRemoteDesktop() {
            override suspend fun sendKey(event: RemoteKeyEvent, down: Boolean) {
                super.sendKey(event, down)
                gate.await()
            }
        }
        val actor = RemoteInputActor(peer) { error("move flood must not disconnect") }
        backgroundScope.launch { actor.run() }
        val key = RemoteKeyEvent(scancode = 30)
        actor.submit(RemoteInputActor.KeyWrite(key, true))
        testScheduler.runCurrent()
        fun pointer(x: Int, mask: Int, wheel: Boolean = false) =
            actor.submit(RemoteInputActor.PointerWrite(x, 0, mask, wheel))
        repeat(100_000) { pointer(it, 0) }
        assertEquals(1, actor.pendingCount)
        pointer(10, 1)
        repeat(100_000) { pointer(it, 1) }
        pointer(20, 0)
        pointer(21, 8, true)
        pointer(21, 0, true)
        pointer(24, 0)
        actor.submit(RemoteInputActor.LockWrite(LockKeys(false, true, false)))
        actor.submit(RemoteInputActor.KeyWrite(key, false))
        assertEquals(9, actor.pendingCount)
        gate.complete(Unit)
        testScheduler.advanceTimeBy(100)
        testScheduler.runCurrent()
        assertEquals(listOf(99999 to 0, 10 to 1, 99999 to 1, 20 to 0, 21 to 8, 21 to 0, 24 to 0),
            peer.pointers.map { it.first to it.third })
        assertEquals(listOf(key to true, key to false), peer.keys)
        assertEquals(listOf(Triple(false, true, false)), peer.lockSyncs)
        actor.stop()
        pointer(25, 0)
        assertEquals(0, actor.pendingCount)
    }
}
