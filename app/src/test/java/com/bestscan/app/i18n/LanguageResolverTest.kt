package com.bestscan.app.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LanguageResolverTest {

    @Test
    fun regionalVariants_mapToExactSupportedLanguages() {
        val expected = mapOf(
            "ar-DZ" to AppLanguage.AR,
            "ar-MA" to AppLanguage.AR,
            "ar-TN" to AppLanguage.AR,
            "ar-EG" to AppLanguage.AR,
            "ar-SA" to AppLanguage.AR,
            "ar-AE" to AppLanguage.AR,
            "ar_DZ" to AppLanguage.AR,
            "fr-FR" to AppLanguage.FR,
            "fr-CA" to AppLanguage.FR,
            "fr-BE" to AppLanguage.FR,
            "en-US" to AppLanguage.EN,
            "en-GB" to AppLanguage.EN,
            "en-CA" to AppLanguage.EN,
            "de-DE" to AppLanguage.DE,
            "de-AT" to AppLanguage.DE,
            "es-ES" to AppLanguage.ES,
            "es-MX" to AppLanguage.ES,
            "tr-TR" to AppLanguage.TR
        )

        expected.forEach { (tag, lang) ->
            assertEquals("Tag $tag should resolve to $lang", lang, AppLanguage.fromLanguageTagOrNull(tag))
            assertEquals(
                "Locale for $tag should resolve to $lang",
                lang,
                LanguageResolver.resolveFromLocales(listOf(Locale.forLanguageTag(tag.replace('_', '-'))))
            )
        }
    }

    @Test
    fun orderedSystemLanguages_selectsFirstSupportedOrFallsBackToEnglish() {
        assertEquals(
            AppLanguage.AR,
            LanguageResolver.resolveFromLanguageTags(listOf("ja-JP", "ar-DZ", "fr-FR"))
        )
        assertEquals(
            AppLanguage.FR,
            LanguageResolver.resolveFromLanguageTags(listOf("zh-CN", "fr-CA", "en-US"))
        )
        assertEquals(
            AppLanguage.DE,
            LanguageResolver.resolveFromLanguageTags(listOf("ru-RU", "de-AT", "es-ES"))
        )
        assertEquals(
            AppLanguage.ES,
            LanguageResolver.resolveFromLanguageTags(listOf("pt-BR", "es-MX", "tr-TR"))
        )
        assertEquals(
            AppLanguage.TR,
            LanguageResolver.resolveFromLanguageTags(listOf("ko-KR", "tr-TR", "ar-SA"))
        )
        // Unsupported languages fall back cleanly to English
        assertEquals(
            AppLanguage.EN,
            LanguageResolver.resolveFromLanguageTags(listOf("ja-JP", "zh-Hans-CN", "ru-RU"))
        )
        assertEquals(AppLanguage.EN, LanguageResolver.resolveFromLocales(emptyList()))
        assertNull(AppLanguage.fromLanguageTagOrNull("ja-JP"))
    }

    @Test
    fun preferenceResolution_manualOverridesSystem_andSystemFollowsChanges() {
        val arabicDevice = listOf(Locale.forLanguageTag("ar-DZ"))
        val frenchDevice = listOf(Locale.forLanguageTag("fr-FR"))
        val japaneseDevice = listOf(Locale.forLanguageTag("ja-JP"))

        // Automatic mode tracks system language changes dynamically
        assertEquals(
            AppLanguage.AR,
            LanguageResolver.resolveEffectiveLanguage(AppLanguagePreference.System, arabicDevice)
        )
        assertEquals(
            AppLanguage.FR,
            LanguageResolver.resolveEffectiveLanguage(AppLanguagePreference.System, frenchDevice)
        )
        assertEquals(
            AppLanguage.EN,
            LanguageResolver.resolveEffectiveLanguage(AppLanguagePreference.System, japaneseDevice)
        )

        // Manual mode ignores system language changes
        val manualGerman = AppLanguagePreference.Manual(AppLanguage.DE)
        assertEquals(
            AppLanguage.DE,
            LanguageResolver.resolveEffectiveLanguage(manualGerman, arabicDevice)
        )
        assertEquals(
            AppLanguage.DE,
            LanguageResolver.resolveEffectiveLanguage(manualGerman, frenchDevice)
        )
    }

    @Test
    fun storageMigration_preservesLegacyManualChoicesAndDefaultsFreshInstallToSystem() {
        // Fresh install (key absent) -> Automatic
        assertEquals(AppLanguagePreference.System, AppLanguagePreference.fromStorageValue(null))
        assertEquals(AppLanguagePreference.System, AppLanguagePreference.fromStorageValue(""))
        assertEquals(AppLanguagePreference.System, AppLanguagePreference.fromStorageValue("system"))

        // Legacy manual preferences -> preserved as Manual
        AppLanguage.entries.forEach { lang ->
            assertEquals(
                AppLanguagePreference.Manual(lang),
                AppLanguagePreference.fromStorageValue(lang.code)
            )
            assertEquals(lang.code, AppLanguagePreference.Manual(lang).storageValue())
        }
        assertEquals("system", AppLanguagePreference.System.storageValue())
    }

    @Test
    fun allSixLanguages_haveCompleteLocalizationAndCorrectDirectionality() {
        assertEquals(6, AppLanguage.entries.size)
        AppLanguage.entries.forEach { lang ->
            val strings = stringsFor(lang)
            assertTrue("${lang.code} nativeName must not be blank", lang.nativeName.isNotBlank())
            assertTrue("${lang.code} languageAuto must not be blank", strings.languageAuto.isNotBlank())
            assertTrue(
                "${lang.code} languageAutoCurrentFormat must contain placeholder",
                strings.languageAutoCurrentFormat.contains("%1\$s")
            )
            assertTrue("${lang.code} errorProtectionRecoveryRequired must not be blank", strings.errorProtectionRecoveryRequired.isNotBlank())
            assertTrue("${lang.code} errorMissingIndexRecovery must not be blank", strings.errorMissingIndexRecovery.isNotBlank())
            assertTrue("${lang.code} recoveryRequiredBadge must not be blank", strings.recoveryRequiredBadge.isNotBlank())
            if (lang == AppLanguage.AR) {
                assertTrue("Arabic must be RTL", lang.isRtl)
            } else {
                assertFalse("${lang.code} must be LTR", lang.isRtl)
            }
        }
    }
}
