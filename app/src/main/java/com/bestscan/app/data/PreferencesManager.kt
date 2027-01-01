package com.bestscan.app.data

import android.content.Context
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppThemeMode
import java.util.Locale

class PreferencesManager(context: Context) {
    private val prefs = context.getSharedPreferences("bestscan_prefs", Context.MODE_PRIVATE)

    fun getLanguage(): AppLanguage {
        val saved = prefs.getString("language", null)
        if (saved != null) return AppLanguage.fromCode(saved)
        return AppLanguage.fromCode(Locale.getDefault().language)
    }

    fun setLanguage(language: AppLanguage) {
        prefs.edit().putString("language", language.code).apply()
    }

    fun getThemeMode(): AppThemeMode {
        return AppThemeMode.fromCode(prefs.getString("theme_mode", null))
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString("theme_mode", mode.code).apply()
    }
}
