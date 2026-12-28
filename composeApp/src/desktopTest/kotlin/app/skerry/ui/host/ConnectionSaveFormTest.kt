package app.skerry.ui.host

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import app.skerry.shared.host.Host
import app.skerry.shared.host.HostStore
import app.skerry.ui.app.DesktopDesignState
import app.skerry.ui.app.LocalHosts
import app.skerry.ui.app.LocalVault
import app.skerry.ui.app.MobileDesignState
import app.skerry.ui.app.UiTags
import app.skerry.ui.desktop.CROSS_THREAD_TIMEOUT_MS
import app.skerry.ui.desktop.EmptyVault
import app.skerry.ui.desktop.onField
import app.skerry.ui.desktop.press
import app.skerry.ui.desktop.runForm
import app.skerry.ui.desktop.string
import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.conn_field_name
import app.skerry.ui.generated.resources.conn_refresh_failed
import app.skerry.ui.generated.resources.conn_save_failed
import app.skerry.ui.mobile.MobileNewConnectionSheet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ConnectionSaveFormTest {
    @Test
    fun `desktop locks the editor during write and after commit until refresh`() = checkEditor(mobile = false)

    @Test
    fun `mobile locks the editor during write and after commit until refresh`() = checkEditor(mobile = true)

    private fun checkEditor(mobile: Boolean) {
        val host = Host("id", "web", "example.org", 22, "user")
        val desktop = DesktopDesignState().apply { openEditModal(host) }
        val phone = MobileDesignState().apply { openEditConn(host) }
        val store = DelayedWrites(FakeHostStore(host))
        val hosts = HostManagerController(store) { error("must edit the original") }
        runForm(content = {
            CompositionLocalProvider(LocalHosts provides hosts, LocalVault provides EmptyVault) {
                if (mobile) {
                    Box(Modifier.size(360.dp, 420.dp)) {
                        if (phone.sheetNewConn) MobileNewConnectionSheet(phone)
                    }
                } else if (desktop.modalOpen) {
                    NewConnectionModal(desktop, host)
                }
            }
        }) {
            val writeError = string(Res.string.conn_save_failed)
            val readError = string(Res.string.conn_refresh_failed)
            try {
                if (mobile) {
                    onNodeWithTag(UiTags.FORM_SAVE).assertIsNotDisplayed()
                    onNodeWithTag(UiTags.FORM_SAVE).performScrollTo().assertIsDisplayed().performClick()
                } else {
                    press(UiTags.FORM_SAVE)
                }
                // Let the short busy state reset the sheet's scroll range before the failure.
                onAllNodes(hasSetTextAction(), useUnmergedTree = true).assertCountEquals(0)
            } finally {
                store.failFirst.countDown()
            }
            waitUntil(timeoutMillis = CROSS_THREAD_TIMEOUT_MS) {
                onAllNodesWithText(writeError, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            if (mobile) {
                onNodeWithText(writeError, useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag(UiTags.FORM_SAVE).assertIsDisplayed()
                onField(Res.string.conn_field_name).performScrollTo()
            }
            onField(Res.string.conn_field_name).performTextReplacement("edited")
            try {
                press(UiTags.FORM_SAVE)
                onNodeWithTag(UiTags.FORM_SAVE).assertIsNotEnabled()
                onAllNodes(hasSetTextAction(), useUnmergedTree = true).assertCountEquals(0)
            } finally {
                store.release.countDown()
            }
            waitUntil(timeoutMillis = CROSS_THREAD_TIMEOUT_MS) { onAllNodesWithText(readError).fetchSemanticsNodes().isNotEmpty() }
            onAllNodes(hasSetTextAction(), useUnmergedTree = true).assertCountEquals(0)
            press(UiTags.FORM_SAVE)
            waitUntil(timeoutMillis = CROSS_THREAD_TIMEOUT_MS) { if (mobile) !phone.sheetNewConn else !desktop.modalOpen }
            assertEquals(2, store.attempts)
            assertEquals("edited", hosts.hosts.single().label)
        }
    }

    private class DelayedWrites(private val data: FakeHostStore) : HostStore by data {
        val failFirst = CountDownLatch(1)
        val release = CountDownLatch(1)
        var attempts = 0
        private var failReload = false

        override fun put(host: Host) {
            attempts++
            if (attempts == 1) {
                check(failFirst.await(10, TimeUnit.SECONDS))
                error("first write fails")
            }
            check(release.await(10, TimeUnit.SECONDS))
            data.put(host)
            failReload = true
        }

        override fun all(): List<Host> {
            if (failReload) {
                failReload = false
                error("first refresh fails")
            }
            return data.all()
        }
    }
}
