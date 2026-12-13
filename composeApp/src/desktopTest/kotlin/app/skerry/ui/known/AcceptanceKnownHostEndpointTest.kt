package app.skerry.ui.known

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import app.skerry.shared.ssh.HostKeyMismatch
import app.skerry.shared.ssh.HostKeyMismatchStore
import app.skerry.shared.ssh.KnownHost
import app.skerry.shared.ssh.KnownHostsStore
import app.skerry.ui.app.LocalKnownHosts
import app.skerry.ui.app.MobileDesignState
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.lib_known_forget_key
import app.skerry.ui.mobile.MobileKnownScreen
import kotlin.test.Test
import kotlin.test.assertEquals

/** #499: distinguish keys for two ports before choosing which one to forget. */
@OptIn(ExperimentalTestApi::class)
class AcceptanceKnownHostEndpointTest {
    @Test fun desktopListsBothPorts() = endpoints(mobile = false)
    @Test fun mobileListsBothPorts() = endpoints(mobile = true)

    private fun endpoints(mobile: Boolean) {
        val controller = controller()
        runForm({
            CompositionLocalProvider(LocalKnownHosts provides controller) {
                if (mobile) MobileKnownScreen(MobileDesignState()) else KnownHostsView()
            }
        }) {
            onNodeWithText("127.0.0.1:18222").assertIsDisplayed()
            onNodeWithText("127.0.0.1:18224").assertIsDisplayed()
        }
    }

    @Test fun mobileForgetSheetNamesThePortAndRetainsOtherKey() {
        val controller = controller()
        runForm({
            CompositionLocalProvider(LocalKnownHosts provides controller) { MobileKnownScreen(MobileDesignState()) }
        }) {
            onNodeWithText("127.0.0.1:18222").performTouchInput { longClick() }
            waitForIdle()
            // One endpoint in the row, one in the action sheet title.
            assertEquals(2, onAllNodesWithText("127.0.0.1:18222").fetchSemanticsNodes().size)
            onNodeWithText(string(Res.string.lib_known_forget_key)).performClick()
            waitForIdle()
            assertEquals(listOf(18224), controller.entries.map { it.host.port })
            onNodeWithText("127.0.0.1:18224").assertIsDisplayed()
        }
    }

    private fun controller(): KnownHostsController = KnownHostsController(EndpointStore(), NoMismatches)
}

private class EndpointStore : KnownHostsStore {
    private val hosts = listOf(18222, 18224).map {
        KnownHost("127.0.0.1", it, "ssh-ed25519", "SHA256:key$it", "2026-12-13")
    }.toMutableList()
    override fun all() = hosts.toList()
    override fun add(host: KnownHost) { hosts += host }
    override fun replace(host: KnownHost) { remove(host.host, host.port, host.keyType); add(host) }
    override fun remove(host: String, port: Int, keyType: String) {
        hosts.removeAll { it.host == host && it.port == port && it.keyType == keyType }
    }
}

private object NoMismatches : HostKeyMismatchStore {
    override fun all(): List<HostKeyMismatch> = emptyList()
    override fun record(mismatch: HostKeyMismatch) = Unit
    override fun clear(host: String, port: Int, keyType: String) = Unit
}
