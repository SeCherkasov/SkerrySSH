package app.skerry.ui.settings

import app.skerry.ui.generated.resources.Res
import app.skerry.ui.generated.resources.settings_security_lock_device
import app.skerry.ui.generated.resources.settings_security_lock_device_desc
import app.skerry.ui.i18n.withLocale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceLockTriggerTest {
    @Test
    fun mobileLockDescribesTheKeyguardTriggerInEveryLanguage() = runBlocking {
        val triggers = mapOf(
            "en" to ("Lock with the device" to "Locking the device locks the vault."),
            "ru" to ("Блокировать вместе с устройством" to "При блокировке устройства хранилище блокируется."),
            "de" to ("Mit dem Gerät sperren" to "Wenn du das Gerät sperrst, wird der Tresor gesperrt."),
            "tr" to ("Cihazla birlikte kilitle" to "Cihaz kilitlendiğinde kasa da kilitlenir."),
            "zh" to ("随设备锁定" to "锁定设备时，保险库也会锁定。"),
        )
        for ((language, trigger) in triggers) withLocale(language) {
            assertEquals(trigger.first, getString(Res.string.settings_security_lock_device))
            assertTrue(getString(Res.string.settings_security_lock_device_desc).startsWith(trigger.second), language)
        }
    }
}
