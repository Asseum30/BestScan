package com.bestscan.app.data

import android.content.Context
import android.content.res.Configuration
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.i18n.AppThemeMode
import com.bestscan.app.i18n.LanguageResolver

/**
 * Persistent app preferences for BestScan.
 *
 * Language migration & single-source-of-truth rules:
 * - Fresh installs have no stored `"language"` entry and default to [AppLanguagePreference.System]
 *   ("Follow system language").
 * - Legacy versions only wrote `"language"` when the user explicitly tapped a language selector;
 *   any pre-existing `"language"` value (`ar`, `en`, `fr`, `de`, `es`, `tr`) is preserved as
 *   [AppLanguagePreference.Manual].
 * - On Android 13+ (API 33+), any legacy manual preference is migrated once into [android.app.LocaleManager],
 *   after which Android's per-app language setting is the single authoritative preference source so
 *   changes made either in-app or in Android System Settings stay synchronized.
 */
class PreferencesManager internal constructor(
    context: Context,
    prefsName: String,
    private val syncSystemPerAppLocale: Boolean
) {
    constructor(context: Context) : this(context, DEFAULT_PREFS_NAME, syncSystemPerAppLocale = true)

    companion object {
        const val DEFAULT_PREFS_NAME = "bestscan_prefs"
        internal const val KEY_LANGUAGE = "language"
        internal const val KEY_PER_APP_LOCALE_MIGRATED = "per_app_locale_migrated"
        internal const val KEY_THEME_MODE = "theme_mode"
    }

    private val appContext = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    fun getLanguagePreference(): AppLanguagePreference {
        val savedRaw = prefs.getString(KEY_LANGUAGE, null)
        val storedPref = AppLanguagePreference.fromStorageValue(savedRaw)

        if (syncSystemPerAppLocale) {
            val systemPerApp = LanguageResolver.readAndroid13PerAppPreference(appContext)
            if (systemPerApp != null) {
                val migrated = prefs.getBoolean(KEY_PER_APP_LOCALE_MIGRATED, false)
                if (!migrated) {
                    return if (systemPerApp is AppLanguagePreference.System && storedPref is AppLanguagePreference.Manual) {
                        // Preserve legacy manual language by migrating it once into Android 13+ LocaleManager
                        LanguageResolver.syncAndroid13PerAppPreference(appContext, storedPref)
                        prefs.edit().putBoolean(KEY_PER_APP_LOCALE_MIGRATED, true).apply()
                        storedPref
                    } else {
                        val editor = prefs.edit().putBoolean(KEY_PER_APP_LOCALE_MIGRATED, true)
                        if (systemPerApp is AppLanguagePreference.Manual) {
                            editor.putString(KEY_LANGUAGE, systemPerApp.storageValue())
                        }
                        editor.apply()
                        systemPerApp
                    }
                }
                // After one-time migration on API 33+, Android 13+ per-app LocaleManager is authoritative
                if (savedRaw != null && storedPref != systemPerApp) {
                    prefs.edit().putString(KEY_LANGUAGE, systemPerApp.storageValue()).apply()
                }
                return systemPerApp
            }
        }

        return storedPref
    }

    fun setLanguagePreference(preference: AppLanguagePreference) {
        prefs.edit()
            .putString(KEY_LANGUAGE, preference.storageValue())
            .putBoolean(KEY_PER_APP_LOCALE_MIGRATED, true)
            .apply()
        if (syncSystemPerAppLocale) {
            LanguageResolver.syncAndroid13PerAppPreference(appContext, preference)
        }
    }

    fun resolveLanguage(configuration: Configuration? = null): Pair<AppLanguagePreference, AppLanguage> {
        val pref = getLanguagePreference()
        val systemLocales = LanguageResolver.readOrderedSystemLocales(appContext, configuration)
        val effective = LanguageResolver.resolveEffectiveLanguage(pref, systemLocales)
        return pref to effective
    }

    fun getLanguage(configuration: Configuration? = null): AppLanguage =
        resolveLanguage(configuration).second

    fun setLanguage(language: AppLanguage) {
        setLanguagePreference(AppLanguagePreference.Manual(language))
    }

    fun getThemeMode(): AppThemeMode {
        return AppThemeMode.fromCode(prefs.getString(KEY_THEME_MODE, null))
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.code).apply()
    }
}
