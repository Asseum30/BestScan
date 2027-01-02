package com.bestscan.app.i18n

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bestscan.app.BestScanAppHost
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.MetadataStore
import com.bestscan.app.data.PreferencesManager
import com.bestscan.app.data.StorageReadResult
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.PinManager
import com.bestscan.app.viewmodel.BestScanViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LanguageLocalizationAndroidTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun configWithLocales(vararg tags: String): Configuration {
        val cfg = Configuration()
        val locales = tags.map { Locale.forLanguageTag(it) }.toTypedArray()
        cfg.setLocales(LocaleList(*locales))
        return cfg
    }

    private fun isolatedPrefs(name: String = "test_lang_${UUID.randomUUID()}"): PreferencesManager {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        return PreferencesManager(target, name, syncSystemPerAppLocale = false)
    }

    @Test
    fun freshInstall_defaultsToSystemAndResolvesAllSupportedLanguagesAndVariants() {
        val prefs = isolatedPrefs()
        assertEquals(AppLanguagePreference.System, prefs.getLanguagePreference())

        assertEquals(AppLanguage.AR, prefs.getLanguage(configWithLocales("ar-DZ")))
        assertEquals(AppLanguage.AR, prefs.getLanguage(configWithLocales("ar-SA")))
        assertEquals(AppLanguage.FR, prefs.getLanguage(configWithLocales("fr-CA")))
        assertEquals(AppLanguage.EN, prefs.getLanguage(configWithLocales("en-GB")))
        assertEquals(AppLanguage.DE, prefs.getLanguage(configWithLocales("de-AT")))
        assertEquals(AppLanguage.ES, prefs.getLanguage(configWithLocales("es-MX")))
        assertEquals(AppLanguage.TR, prefs.getLanguage(configWithLocales("tr-TR")))
        // Ordered multi-locale preference
        assertEquals(AppLanguage.FR, prefs.getLanguage(configWithLocales("ja-JP", "fr-BE", "en-US")))
        // Unsupported system locales fall back to English
        assertEquals(AppLanguage.EN, prefs.getLanguage(configWithLocales("ja-JP", "ru-RU")))
    }

    @Test
    fun manualOverridePersistsAcrossRestart_ignoresSystemChanges_andCanReturnToAuto() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "test_manual_${UUID.randomUUID()}"
        val prefs1 = PreferencesManager(target, prefsName, syncSystemPerAppLocale = false)

        // Switch to manual Turkish
        prefs1.setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.TR))

        // Simulate restart (new PreferencesManager reading same SharedPreferences)
        val prefs2 = PreferencesManager(target, prefsName, syncSystemPerAppLocale = false)
        assertEquals(AppLanguagePreference.Manual(AppLanguage.TR), prefs2.getLanguagePreference())
        // System language change to Arabic must NOT overwrite manual Turkish
        assertEquals(AppLanguage.TR, prefs2.getLanguage(configWithLocales("ar-DZ")))

        // Switch back to Automatic -> immediately follows system language again
        prefs2.setLanguagePreference(AppLanguagePreference.System)
        val prefs3 = PreferencesManager(target, prefsName, syncSystemPerAppLocale = false)
        assertEquals(AppLanguagePreference.System, prefs3.getLanguagePreference())
        assertEquals(AppLanguage.AR, prefs3.getLanguage(configWithLocales("ar-DZ")))
        assertEquals(AppLanguage.DE, prefs3.getLanguage(configWithLocales("de-DE")))
    }

    @Test
    fun legacyExistingUserManualLanguage_isPreservedOnMigration() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "test_legacy_${UUID.randomUUID()}"
        // Simulate pre-upgrade user who manually saved French in SharedPreferences
        target.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(PreferencesManager.KEY_LANGUAGE, "fr")
            .commit()

        val migrated = PreferencesManager(target, prefsName, syncSystemPerAppLocale = false)
        assertEquals(AppLanguagePreference.Manual(AppLanguage.FR), migrated.getLanguagePreference())
        assertEquals(AppLanguage.FR, migrated.getLanguage(configWithLocales("ar-EG")))
    }

    @Test
    fun android13PerAppLocaleIntegration_syncsCleanlyOnApi33PlusAndNoOpsOnOlderApi() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "test_api33_${UUID.randomUUID()}"
        val prefs = PreferencesManager(target, prefsName, syncSystemPerAppLocale = true)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                prefs.setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.FR))
                assertEquals(
                    AppLanguagePreference.Manual(AppLanguage.FR),
                    LanguageResolver.readAndroid13PerAppPreference(target)
                )
                prefs.setLanguagePreference(AppLanguagePreference.System)
                assertEquals(
                    AppLanguagePreference.System,
                    LanguageResolver.readAndroid13PerAppPreference(target)
                )
            } else {
                // On API 24-32, LocaleManager bridge is safely null/no-op and SharedPreferences drives state
                assertEquals(null, LanguageResolver.readAndroid13PerAppPreference(target))
                prefs.setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.DE))
                assertEquals(AppLanguagePreference.Manual(AppLanguage.DE), prefs.getLanguagePreference())
            }
        } finally {
            LanguageResolver.syncAndroid13PerAppPreference(target, AppLanguagePreference.System)
        }
    }

    @Test
    fun rtlLtrSwitch_darkLightTheme_andPinLockHoldAcrossLanguageChangeAndProcessRecreation() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        PDFBoxResourceLoader.init(target)
        val isolatedContext = object : ContextWrapper(target) {
            override fun getFilesDir() = tmp.root
            override fun getCacheDir() = File(tmp.root, "cache").apply { mkdirs() }
        }
        val docsDir = tmp.newFolder("documents")
        val lockedPdf = File(docsDir, "secret.pdf")
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(200, 300, 1).create())
            page.canvas.drawColor(Color.WHITE)
            pdf.finishPage(page)
            lockedPdf.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        assertTrue(DocumentCrypto.encryptFileInPlace(lockedPdf))

        val pinHash = PinManager.hashPin("2468", iterations = 2_000)
        val lockedDoc = ScannedDocument(
            id = "locked_lang_doc",
            name = "Secret Contract",
            pdfPath = lockedPdf.absolutePath,
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1_000L,
            pinHash = pinHash
        )
        runBlocking {
            assertTrue(
                MetadataStore(docsDir).mutateDocuments(syncBackup = true) { listOf(lockedDoc) } is StorageReadResult.Success
            )
        }

        val prefsName = "test_ui_lang_${UUID.randomUUID()}"
        val prefs = PreferencesManager(target, prefsName, syncSystemPerAppLocale = false)
        prefs.setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.AR))

        val app = target.applicationContext as Application
        val vm = BestScanViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(mapOf("active_doc_id" to lockedDoc.id)),
            repository = DocumentRepository(isolatedContext),
            prefs = prefs
        )

        var observedLayoutDirection: LayoutDirection? = null
        composeRule.setContent {
            val state by vm.uiState.collectAsState()
            BestScanTheme(language = state.language, themeMode = state.themeMode) {
                observedLayoutDirection = LocalLayoutDirection.current
                BestScanAppHost(activity = composeRule.activity, vm = vm)
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) { vm.uiState.value.libraryLoaded }

        // 1. Arabic renders RTL and restored locked document MUST demand PIN (never bypassed!)
        composeRule.waitForIdle()
        assertEquals(LayoutDirection.Rtl, observedLayoutDirection)
        composeRule.onNodeWithText(stringsFor(AppLanguage.AR).pinEnterTitle).assertIsDisplayed()
        assertFalse(vm.uiState.value.sessionUnlockedDocIds.contains(lockedDoc.id))

        // 2. Switching language dynamically (Arabic RTL -> French LTR + Light theme) updates UI & direction
        //    AND STILL keeps the locked document gated behind PIN verification!
        vm.setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.FR))
        vm.setThemeMode(AppThemeMode.LIGHT)
        composeRule.waitForIdle()
        assertEquals(LayoutDirection.Ltr, observedLayoutDirection)
        composeRule.onNodeWithText(stringsFor(AppLanguage.FR).pinEnterTitle).assertIsDisplayed()
        assertFalse(vm.uiState.value.sessionUnlockedDocIds.contains(lockedDoc.id))

        // 3. Simulate process recreation with SavedStateHandle still pointing to lockedDoc:
        //    new ViewModel preserves manual FR preference AND still has empty sessionUnlockedDocIds!
        val recreatedVm = BestScanViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(mapOf("active_doc_id" to lockedDoc.id)),
            repository = DocumentRepository(isolatedContext),
            prefs = PreferencesManager(target, prefsName, syncSystemPerAppLocale = false)
        )
        assertEquals(AppLanguagePreference.Manual(AppLanguage.FR), recreatedVm.uiState.value.languagePreference)
        assertEquals(AppLanguage.FR, recreatedVm.uiState.value.language)
        assertTrue(recreatedVm.uiState.value.sessionUnlockedDocIds.isEmpty())
    }

    @Test
    fun settingsScreen_showsAutomaticAndAllSixNativeLanguages_andSwitchesModes() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val isolatedContext = object : ContextWrapper(target) {
            override fun getFilesDir() = tmp.root
            override fun getCacheDir() = File(tmp.root, "cache").apply { mkdirs() }
        }
        val prefs = PreferencesManager(target, "test_me_tab_${UUID.randomUUID()}", syncSystemPerAppLocale = false)
        val app = target.applicationContext as Application
        val vm = BestScanViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(mapOf("selected_tab" to 3)),
            repository = DocumentRepository(isolatedContext),
            prefs = prefs
        )
        vm.setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.EN))

        composeRule.setContent {
            val state by vm.uiState.collectAsState()
            BestScanTheme(language = state.language, themeMode = state.themeMode) {
                BestScanAppHost(activity = composeRule.activity, vm = vm)
            }
        }
        composeRule.waitForIdle()

        // All 7 language choices (Automatic + 6 native names) must be displayed in MeTab
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(stringsFor(AppLanguage.EN).languageAuto))
        composeRule.onNodeWithText(stringsFor(AppLanguage.EN).languageAuto).assertIsDisplayed()
        AppLanguage.entries.forEach { lang ->
            composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(lang.nativeName))
            composeRule.onNodeWithText(lang.nativeName).assertIsDisplayed()
        }

        // Tap Español -> switches immediately to Spanish manual mode
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(AppLanguage.ES.nativeName))
        composeRule.onNodeWithText(AppLanguage.ES.nativeName).performClick()
        composeRule.waitForIdle()
        assertEquals(AppLanguagePreference.Manual(AppLanguage.ES), vm.uiState.value.languagePreference)
        assertEquals(AppLanguage.ES, vm.uiState.value.language)

        // Tap Automatic (in Spanish) -> returns to System mode
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(stringsFor(AppLanguage.ES).languageAuto))
        composeRule.onNodeWithText(stringsFor(AppLanguage.ES).languageAuto).performClick()
        composeRule.waitForIdle()
        assertEquals(AppLanguagePreference.System, vm.uiState.value.languagePreference)
    }
}
