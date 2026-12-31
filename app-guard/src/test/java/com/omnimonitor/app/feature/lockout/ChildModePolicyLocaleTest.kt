package com.omnimonitor.app.feature.lockout

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same Settings pages in the phone's language, with the labels that Settings itself supplies. */
class ChildModePolicyLocaleTest {
    private class Language(
        val locale: String,
        val forceStop: String,
        val uninstall: String,
        val accessibility: String,
        val dateAndTime: String,
        val notifications: String,
        val display: String
    )

    private val languages = listOf(
        Language("de-DE", "Beenden erzwingen", "Deinstallieren", "Bedienungshilfen", "Datum & Uhrzeit", "Benachrichtigungen", "Display"),
        Language("es-ES", "Forzar detención", "Desinstalar", "Accesibilidad", "Fecha y hora", "Notificaciones", "Pantalla"),
        Language("hi-IN", "ज़बरदस्ती रोकें", "अनइंस्टॉल करें", "सुलभता", "तारीख और समय", "सूचनाएं", "डिसप्ले"),
        Language("ar-EG", "فرض الإيقاف", "إلغاء التثبيت", "أدوات تمكين الوصول", "التاريخ والوقت", "الإشعارات", "الشاشة"),
        Language("tr-TR", "Durmaya zorla", "Yüklemeyi kaldır", "Erişilebilirlik", "Tarih ve saat", "Bildirimler", "Ekran"),
        Language("ja-JP", "強制停止", "アンインストール", "ユーザー補助", "日付と時刻", "通知", "ディスプレイ")
    )
    private val realLocale = Locale.getDefault()
    private val settings = "com.android.settings"
    private val generic = "com.android.settings.SubSettings"

    @After
    fun tearDown() = Locale.setDefault(realLocale)

    private fun inEachLanguage(check: (Language) -> Unit) {
        for (language in languages) {
            Locale.setDefault(Locale.forLanguageTag(language.locale))
            check(language)
        }
    }

    private fun Language.blocks(text: String, title: String? = null) = ChildModePolicy.isSensitiveSettingsPage(
        settings, text, generic,
        localizedDestructiveTerms = setOf(forceStop, uninstall),
        screenTitle = title,
        localizedSensitiveTitles = setOf(accessibility, dateAndTime)
    )

    @Test
    fun ourAppInfoPage_isBlocked() = inEachLanguage {
        assertTrue(it.locale, it.blocks("OmniGuard ${it.uninstall} ${it.forceStop} ${it.notifications}"))
        assertTrue(it.locale, it.blocks("OmniGuard ${it.forceStop}"))
    }

    @Test
    fun screensThatCanWeakenTheGuard_areBlockedByTheirTitle() = inEachLanguage {
        assertTrue(it.locale, it.blocks("${it.accessibility} TalkBack", title = it.accessibility))
        assertTrue(it.locale, it.blocks(it.dateAndTime, title = " ${it.dateAndTime} "))
    }

    @Test
    fun theMainListAndHarmlessScreens_stayOpen() = inEachLanguage {
        assertFalse(it.locale, it.blocks("${it.display} ${it.accessibility} ${it.dateAndTime}", title = "Settings"))
        assertFalse(it.locale, it.blocks(it.display, title = it.display))
        // Another app's info page can stop only that app.
        assertFalse(it.locale, it.blocks("Calculator ${it.uninstall} ${it.forceStop}"))
    }

    @Test
    fun englishWords_areRecognisedWhateverTheSystemLanguageIs() = inEachLanguage {
        // In Turkish, a capital I does not normally become a plain i.
        assertTrue(it.locale, ChildModePolicy.isSensitiveSettingsPage(settings, "OMNIGUARD UNINSTALL"))
        assertTrue(it.locale, ChildModePolicy.isSensitiveSettingsPage(settings, "ACCESSIBILITY"))
        assertFalse(it.locale, ChildModePolicy.isSensitiveSettingsPage(settings, "WI-FI INTERNET"))
    }
}
