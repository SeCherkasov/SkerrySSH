package app.skerry.ui.teams

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import app.skerry.ui.design.Txt
import app.skerry.ui.desktop.runForm
import app.skerry.ui.i18n.withLocale
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** #502: tests the shared summary function used by the picker and shared list on both platforms. */
@OptIn(ExperimentalTestApi::class)
class AcceptanceTeamRunbookCountTest {
    @Test fun englishSummaryUpdatesWhenStepsChange() = runBlocking {
        withLocale("en") {
            val count = mutableStateOf(1)
            runForm({ Txt(runbookSummary(count.value)) }) {
                onNodeWithText("1 step").assertExists()
                runOnIdle { count.value = 2 }
                onNodeWithText("2 steps").assertExists()
            }
        }
    }

    @Test fun russianSummaryUsesAllThreeIntegerPluralForms() = runBlocking {
        withLocale("ru") {
            val count = mutableStateOf(1)
            runForm({ Txt(runbookSummary(count.value)) }) {
                onNodeWithText("1 шаг").assertExists()
                runOnIdle { count.value = 2 }
                onNodeWithText("2 шага").assertExists()
                runOnIdle { count.value = 5 }
                onNodeWithText("5 шагов").assertExists()
                runOnIdle { count.value = 21 }
                onNodeWithText("21 шаг").assertExists()
            }
        }
    }
}
