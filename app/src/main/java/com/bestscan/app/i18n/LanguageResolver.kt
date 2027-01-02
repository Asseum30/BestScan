package com.bestscan.app.i18n

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.core.os.ConfigurationCompat
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Authoritative user language preference:
 * - [System] (default for fresh installs): follows the Android device's ordered preferred
 *   system languages (or falls back to English if none of the 6 supported languages match).
 * - [Manual]: explicit user override that persists across restarts/updates and is never
 *   overwritten by system language changes.
 */
sealed class AppLanguagePreference {
    data object System : AppLanguagePreference()
    data class Manual(val language: AppLanguage) : AppLanguagePreference()

    fun storageValue(): String = when (this) {
        System -> STORAGE_SYSTEM
        is Manual -> language.code
    }

    companion object {
        const val STORAGE_SYSTEM = "system"

        /**
         * Parses persisted SharedPreferences value while preserving legacy manual choices:
         * - `null` (fresh install or existing user who never chose a manual language) -> [System]
         * - `"system"` -> [System]
         * - known supported code (`ar`, `en`, `fr`, `de`, `es`, `tr`) -> [Manual]
         * - unrecognized value -> [System]
         */
        fun fromStorageValue(raw: String?): AppLanguagePreference {
            if (raw.isNullOrBlank() || raw.equals(STORAGE_SYSTEM, ignoreCase = true)) {
                return System
            }
            val parsed = AppLanguage.fromLanguageTagOrNull(raw)
            return if (parsed != null) Manual(parsed) else System
        }
    }
}

/**
 * Offline language resolver supporting BCP-47 regional variants, ordered system locale
 * preference lists, English fallback, and Android 13+ (API 33+) per-app [LocaleManager]
 * integration while remaining fully compatible back to Android 7.0 (API 24).
 */
object LanguageResolver {

    /**
     * Resolves the first supported [AppLanguage] from an ordered list of [Locale]s,
     * falling back to [AppLanguage.EN] if no supported language is present.
     */
    fun resolveFromLocales(locales: List<Locale>): AppLanguage {
        for (locale in locales) {
            val matched = AppLanguage.fromLocaleOrNull(locale)
            if (matched != null) return matched
        }
        return AppLanguage.EN
    }

    /**
     * Resolves the first supported [AppLanguage] from ordered BCP-47 or underscore language
     * tags (e.g., `["ja-JP", "ar-DZ", "fr-FR"]` -> [AppLanguage.AR]), falling back to
     * [AppLanguage.EN] when no supported language matches.
     */
    fun resolveFromLanguageTags(languageTags: List<String>): AppLanguage {
        for (tag in languageTags) {
            val matched = AppLanguage.fromLanguageTagOrNull(tag)
            if (matched != null) return matched
        }
        return AppLanguage.EN
    }

    fun resolveEffectiveLanguage(
        preference: AppLanguagePreference,
        systemLocales: List<Locale>
    ): AppLanguage = when (preference) {
        AppLanguagePreference.System -> resolveFromLocales(systemLocales)
        is AppLanguagePreference.Manual -> preference.language
    }

    /**
     * Reads the device's ordered preferred system locales.
     * On Android 13+ (API 33+), prefers [LocaleManager.getSystemLocales] so system preferences
     * remain visible even when a per-app override is active. On API 24-32, uses
     * [ConfigurationCompat.getLocales] (which reads the ordered [android.os.LocaleList]).
     */
    fun readOrderedSystemLocales(
        context: Context,
        configuration: Configuration? = null
    ): List<Locale> {
        if (configuration == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sysLocales = runCatching {
                context.getSystemService(LocaleManager::class.java)?.systemLocales
            }.getOrNull()
            if (sysLocales != null && !sysLocales.isEmpty) {
                return sysLocales.toList()
            }
        }

        val config = configuration ?: context.resources?.configuration
        if (config != null) {
            val compatList = ConfigurationCompat.getLocales(config)
            if (!compatList.isEmpty) {
                return compatList.toList()
            }
        }

        val defaultList = LocaleListCompat.getAdjustedDefault()
        return if (!defaultList.isEmpty) defaultList.toList() else listOf(Locale.getDefault())
    }

    /**
     * Reads the Android 13+ (API 33+) system per-app language setting from [LocaleManager].
     * Returns:
     * - `null` on API < 33 or when [LocaleManager] is unavailable (e.g., isolated test contexts).
     * - [AppLanguagePreference.System] when per-app locales are empty ("System default").
     * - [AppLanguagePreference.Manual] when an explicit per-app locale is configured.
     */
    fun readAndroid13PerAppPreference(context: Context): AppLanguagePreference? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val localeManager = runCatching {
            context.getSystemService(LocaleManager::class.java)
        }.getOrNull() ?: return null

        val appLocales = runCatching { localeManager.applicationLocales }.getOrNull() ?: return null
        if (appLocales.isEmpty) return AppLanguagePreference.System
        return AppLanguagePreference.Manual(resolveFromLocales(appLocales.toList()))
    }

    /**
     * Applies [preference] to Android 13+ (API 33+) [LocaleManager] so the in-app choice
     * stays synchronized with System Settings -> Apps -> BestScan -> Language.
     * No-op on API 24-32 or if [LocaleManager] is unavailable.
     */
    fun syncAndroid13PerAppPreference(context: Context, preference: AppLanguagePreference): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val localeManager = runCatching {
            context.getSystemService(LocaleManager::class.java)
        }.getOrNull() ?: return false

        val desired = when (preference) {
            AppLanguagePreference.System -> LocaleList.getEmptyLocaleList()
            is AppLanguagePreference.Manual -> LocaleList.forLanguageTags(preference.language.code)
        }
        return runCatching {
            val current = localeManager.applicationLocales
            if (current != desired) {
                localeManager.applicationLocales = desired
            }
            true
        }.getOrDefault(false)
    }

    private fun LocaleList.toList(): List<Locale> {
        val result = ArrayList<Locale>(size())
        for (i in 0 until size()) {
            get(i)?.let { result.add(it) }
        }
        return result
    }

    private fun LocaleListCompat.toList(): List<Locale> {
        val result = ArrayList<Locale>(size())
        for (i in 0 until size()) {
            get(i)?.let { result.add(it) }
        }
        return result
    }
}
