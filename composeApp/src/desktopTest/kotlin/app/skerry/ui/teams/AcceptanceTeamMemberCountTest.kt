package app.skerry.ui.teams

import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.allPluralStringResources
import app.skerry.ui.generated.resources.allStringResources
import app.skerry.ui.i18n.withLocale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #501: rendered resources used by desktop and mobile, independent of string/plural representation. */
class AcceptanceTeamMemberCountTest {
    @Test fun englishMemberCountsUseSingularAndPlural() = runBlocking {
        withLocale("en") {
            for (count in listOf(1, 2, 0, 5)) {
                val members = "$count " + if (count == 1) "member" else "members"
                assertEquals(members, text("lib_teams_members_count", count, count))
                assertEquals("Team · $members · shared vault", text("lib_teams_header_subtitle", count, "Team", count))
            }
        }
    }

    @Test fun germanMemberCountsUseSingularAndPlural() = runBlocking {
        withLocale("de") {
            assertEquals("1 Mitglied", text("lib_teams_members_count", 1, 1))
            assertEquals("2 Mitglieder", text("lib_teams_members_count", 2, 2))
        }
    }

    @Test fun allLocalesRetainTeamNameAndUpdatedCount() = runBlocking {
        for (locale in listOf("en", "ru", "zh", "tr", "de")) withLocale(locale) {
            for (count in listOf(1, 2, 5, 21)) {
                val header = text("lib_teams_header_subtitle", count, "Team", count)
                assertTrue(header.contains("Team") && header.contains(count.toString()), "$locale: $header")
                assertTrue(text("lib_teams_members_count", count, count).contains(count.toString()))
            }
        }
    }

    private suspend fun text(name: String, count: Int, vararg args: Any): String {
        val plural = Res.allPluralStringResources[name]
        return if (plural != null) getPluralString(plural, count, *args)
        else getString(Res.allStringResources.getValue(name), *args)
    }
}
