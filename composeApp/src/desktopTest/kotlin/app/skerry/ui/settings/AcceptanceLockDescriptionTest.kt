package app.skerry.ui.settings

import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.settings_security_auto_lock_desc
import app.skerry.ui.generated.resources.settings_security_lock_device_desc
import app.skerry.ui.generated.resources.settings_security_lock_minimised_desc
import app.skerry.ui.i18n.withLocale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertTrue

/** #505: all lock triggers must explain session lifetime in every supported translation. */
class AcceptanceLockDescriptionTest {
    @Test fun lockDescriptionsSaySessionsStayOpenAndTunnelsStop() = runBlocking {
        val expected = mapOf(
            "en" to ("sessions remain open" to "tunnels stop"),
            "ru" to ("сессии остаются открытыми" to "туннели останавливаются"),
            "zh" to ("会话保持连接" to "隧道停止"),
            "tr" to ("oturumlar açık kalır" to "tüneller durur"),
            "de" to ("Sitzungen bleiben geöffnet" to "Tunnel werden beendet"),
        )
        val descriptions = listOf(
            Res.string.settings_security_auto_lock_desc,
            Res.string.settings_security_lock_device_desc,
            Res.string.settings_security_lock_minimised_desc,
        )
        for ((locale, wording) in expected) withLocale(locale) {
            for (resource in descriptions) {
                val text = getString(resource)
                assertTrue(text.contains(wording.first, ignoreCase = true), "$locale must disclose preserved sessions: $text")
                assertTrue(text.contains(wording.second, ignoreCase = true), "$locale must distinguish tunnel teardown: $text")
            }
        }
    }
}
