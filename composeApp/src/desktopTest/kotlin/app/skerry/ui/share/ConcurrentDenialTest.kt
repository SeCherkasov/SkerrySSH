package app.skerry.ui.share

import java.lang.management.ManagementFactory
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConcurrentDenialTest {
    @Test
    fun `denial holds the request gate until the matching UI state can be cleared`() {
        val fixture = ViewerControlFixture(production = false)
        val denial = FutureTask { fixture.host.answerControlRequest(false) }
        val stateLock = fixture.host.privateField("stateLock")
        val gate = fixture.host.privateField("controlGate") as ControlRequestGate
        val answer = Thread(denial, "concurrent-control-denial").apply { isDaemon = true }
        try {
            runBlocking { fixture.viewer.requestControl() }
            assertTrue((fixture.host.state as ShareUiState.Live).controlRequestPending)
            fixture.clock += CONTROL_PROMPT_FLOOR
            try {
                synchronized(stateLock) {
                    answer.start()
                    val bean = ManagementFactory.getThreadMXBean()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (true) {
                        val info = bean.getThreadInfo(answer.id)
                        if (info?.threadState == Thread.State.BLOCKED &&
                            info.lockInfo?.identityHashCode == System.identityHashCode(stateLock)
                        ) break
                        check(answer.isAlive && System.nanoTime() < deadline) {
                            "The denial did not reach the controller's state lock"
                        }
                        Thread.yield()
                    }
                    // The UI still shows A while the denying thread waits. Admitting B here
                    // would let that thread erase B's row immediately after B is acknowledged.
                    assertFalse(gate.admits("other@test"), "The gate released A before its UI state could be cleared")
                }
            } finally {
                answer.join(5_000)
                check(!answer.isAlive) { "The denial did not finish after releasing the state lock" }
            }
            denial.get()
            assertFalse((fixture.host.state as ShareUiState.Live).controlRequestPending)
            assertTrue(gate.admits("other@test"), "The next viewer must be able to ask after A is denied")
        } finally {
            fixture.close()
        }
    }

    private fun Any.privateField(name: String): Any = javaClass.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(this)
    }
}
