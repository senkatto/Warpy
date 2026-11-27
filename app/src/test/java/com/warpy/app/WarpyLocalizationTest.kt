package com.warpy.app

import com.warpy.app.localization.WarpyLocalization
import com.warpy.app.localization.resolveAppLanguage
import com.warpy.app.model.AppLanguage
import kotlin.test.Test
import kotlin.test.assertEquals

class WarpyLocalizationTest {
    @Test
    fun explicitLanguageRemainsSelected() {
        assertEquals(AppLanguage.English, resolveAppLanguage(AppLanguage.English, "ru"))
        assertEquals(AppLanguage.Russian, resolveAppLanguage(AppLanguage.Russian, "en"))
    }

    @Test
    fun russianKeepsCanonicalTextAndEnglishTranslatesIt() {
        assertEquals(
            "VPN работает",
            WarpyLocalization.text("VPN работает", AppLanguage.Russian, "en"),
        )
        assertEquals(
            "VPN is running",
            WarpyLocalization.text("VPN работает", AppLanguage.English, "ru"),
        )
    }

    @Test
    fun dynamicMessagesAndUnitsAreTranslated() {
        assertEquals(
            "Profiles imported: 3",
            WarpyLocalization.text("Импортировано профилей: 3", AppLanguage.English),
        )
        assertEquals(
            "42 ms",
            WarpyLocalization.text("42 мс", AppLanguage.English),
        )
        assertEquals(
            "The profile failed: the server is not responding",
            WarpyLocalization.text(
                "Профиль не подключился: сервер не отвечает",
                AppLanguage.English,
            ),
        )
    }

    @Test
    fun feedbackFromProfileImportVpnLaunchAndUpdatesIsTranslated() {
        val messages = mapOf(
            "Подключиться к новому профилю?" to "Connect to the new profile?",
            "проверка…" to "checking…",
            "недоступен" to "unavailable",
            "не проверен" to "not checked",
            "Подписка должна использовать HTTPS" to "Subscriptions must use HTTPS",
            "Ошибка загрузки подписки: Сервер подписки вернул HTTP 403" to
                "Subscription loading failed: Subscription server returned HTTP 403",
            "Android запретил запуск VPN. Проверьте разрешение VPN в настройках системы" to
                "Android blocked the VPN from starting. Check VPN permission in system settings",
            "Android не разрешил запустить VPN в фоне. Откройте Warpy и повторите" to
                "Android blocked the VPN from starting in the background. Open Warpy and try again",
            "Файл обновления недоступен" to "The update file is unavailable",
            "Разрешите Warpy устанавливать обновления" to "Allow Warpy to install updates",
            "Доступна версия 1.0.10" to "Version 1.0.10 is available",
        )
        for ((source, expected) in messages) {
            assertEquals(expected, WarpyLocalization.text(source, AppLanguage.English), source)
        }
    }
}
