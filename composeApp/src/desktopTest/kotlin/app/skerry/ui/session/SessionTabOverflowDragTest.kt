package app.skerry.ui.session

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class SessionTabOverflowDragTest {
    @Test
    fun `offscreen tabs do not shift a visible drag destination`() = runDesktopComposeUiTest(width = 300) {
        val drag = TabDragState()
        val ids = (0 until 10).map { "tab$it" }
        setContent {
            Row(Modifier.width(200.dp).horizontalScroll(rememberScrollState())) {
                ids.forEach { id ->
                    Box(Modifier.width(50.dp).height(20.dp).tabBoundsAnchor(drag, id))
                }
            }
        }
        waitForIdle()

        runOnIdle {
            drag.start("tab0", localOffsetX = 25f)
            drag.dragBy(60f) // Past tab1's center, before tab2's center.
            assertEquals(1, drag.currentDropIndex(ids))
        }
    }
}
