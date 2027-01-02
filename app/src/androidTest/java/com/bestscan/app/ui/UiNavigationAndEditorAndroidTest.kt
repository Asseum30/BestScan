package com.bestscan.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.i18n.LocalAppLanguage
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.i18n.stringsFor
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.ui.screens.HomeTab
import com.bestscan.app.ui.screens.PdfViewerScreen
import com.bestscan.app.ui.screens.PostScanEditorScreen
import com.bestscan.app.ui.screens.WordExportModeDialog
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.util.WordExportMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class UiNavigationAndEditorAndroidTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun homeLanguageDropdown_showsAllOptionsAndSelectsExplicitLanguage() {
        val selected = AtomicReference<AppLanguagePreference?>(null)
        val strings = stringsFor(AppLanguage.EN)

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = com.bestscan.app.i18n.AppThemeMode.DARK) {
                CompositionLocalProvider(
                    LocalAppLanguage provides AppLanguage.EN,
                    LocalAppStrings provides strings
                ) {
                    HomeTab(
                        documents = emptyList(),
                        currentLanguage = AppLanguage.EN,
                        languagePreference = AppLanguagePreference.System,
                        onSelectLanguagePreference = { selected.set(it) },
                        onSmartScan = {},
                        onOpenToolsTab = {},
                        onOpenFilesTab = {},
                        onImportImages = {},
                        onImportFiles = {},
                        onScanIdCard = {},
                        onQuickOcr = {},
                        onScanQr = {},
                        onOpenDocument = {},
                        onShareDocument = {},
                        onExportWord = {}
                    )
                }
            }
        }

        // Clicking the language button opens the dropdown instead of cycling immediately
        composeRule.onNodeWithContentDescription(strings.languageSetting).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(strings.languageAuto).assertIsDisplayed()
        composeRule.onNodeWithText(AppLanguage.AR.nativeName).assertIsDisplayed()
        composeRule.onNodeWithText(AppLanguage.FR.nativeName).assertIsDisplayed()
        composeRule.onNodeWithText(AppLanguage.TR.nativeName).assertIsDisplayed()

        // Selecting Français updates preference to Manual(FR)
        composeRule.onNodeWithText(AppLanguage.FR.nativeName).performClick()
        composeRule.waitForIdle()

        assertEquals(AppLanguagePreference.Manual(AppLanguage.FR), selected.get())
    }

    @Test
    fun pdfViewer_systemBackPress_triggersOnBackWithoutExiting() {
        val backTriggered = AtomicBoolean(false)
        val dummyPdf = File(composeRule.activity.cacheDir, "back_test.pdf").apply { writeBytes(byteArrayOf()) }
        val doc = ScannedDocument(
            id = "doc-back",
            name = "Back Test Doc",
            pdfPath = dummyPdf.absolutePath,
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1L
        )

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = com.bestscan.app.i18n.AppThemeMode.DARK) {
                PdfViewerScreen(
                    document = doc,
                    onBack = { backTriggered.set(true) },
                    onAddPagesFromCamera = {},
                    onAddPagesFromGallery = {},
                    onRenameDocument = { _, _ -> },
                    onUpdateTags = { _, _ -> },
                    onSignDocument = { _, _, _ -> },
                    onApplyWatermark = { _, _ -> },
                    onSavePageOrder = { _, _, _ -> },
                    onUpdatePin = { _, _ -> },
                    onOpenShareSheet = {},
                    onExportWord = {},
                    onExportExcel = {},
                    onSaveToGallery = {},
                    onSaveLongImageToGallery = {},
                    onShareLongImage = {},
                    onSaveToDownloads = {},
                    onDeleteDocument = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()

        assertTrue("BackHandler in PdfViewerScreen must invoke onBack", backTriggered.get())
        dummyPdf.delete()
    }

    @Test
    fun wordExportModeDialog_allowsSelectingLayoutOrTextOnly() {
        val picked = AtomicReference<WordExportMode?>(null)
        val strings = stringsFor(AppLanguage.EN)

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = com.bestscan.app.i18n.AppThemeMode.DARK) {
                WordExportModeDialog(
                    onDismiss = {},
                    onSelectMode = { picked.set(it) }
                )
            }
        }

        composeRule.onNodeWithText(strings.wordModeLayoutTitle).assertIsDisplayed()
        composeRule.onNodeWithText(strings.wordModeTextOnlyTitle).assertIsDisplayed()

        composeRule.onNodeWithText(strings.wordModeLayoutTitle).performClick()
        composeRule.waitForIdle()
        assertEquals(WordExportMode.PRESERVE_LAYOUT_WITH_IMAGE, picked.get())
    }

    @Test
    fun postScanEditor_rendersThreeTabsAndHandlesBackPress() {
        val sampleImg = File(composeRule.activity.cacheDir, "studio_sample.jpg")
        val bmp = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(Color.WHITE)
            drawText("BestScan", 100f, 200f, Paint().apply { color = Color.BLACK; textSize = 36f })
        }
        FileOutputStream(sampleImg).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()

        val cancelled = AtomicBoolean(false)
        val strings = stringsFor(AppLanguage.EN)

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = com.bestscan.app.i18n.AppThemeMode.DARK) {
                PostScanEditorScreen(
                    initialPageFiles = listOf(sampleImg),
                    initialTitle = "Bill 2027",
                    canRetake = true,
                    onCancel = { cancelled.set(true) },
                    onRetake = {},
                    onComplete = { _, _, _ -> }
                )
            }
        }
        composeRule.waitForIdle()

        // Verify top bar & Images tab tools
        composeRule.onNodeWithText(strings.studioDone).assertIsDisplayed()
        composeRule.onNodeWithText(strings.studioTabImages).assertIsDisplayed()
        composeRule.onNodeWithText(strings.studioTabMarkup).assertIsDisplayed()
        composeRule.onNodeWithText(strings.studioTabPage).assertIsDisplayed()
        composeRule.onNodeWithText(strings.studioCrop).assertIsDisplayed()
        composeRule.onNodeWithText(strings.studioFilter).assertIsDisplayed()
        composeRule.onNodeWithText(strings.studioRotate).assertIsDisplayed()

        // Switch to Markup tab
        composeRule.onNodeWithText(strings.studioTabMarkup).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioBrush).assertIsDisplayed()
        composeRule.onNodeWithText(strings.studioAddText).assertIsDisplayed()

        // Switch to Page tab
        composeRule.onNodeWithText(strings.studioTabPage).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioPageTitle).assertIsDisplayed()

        // System Back press triggers onCancel cleanly
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertTrue("BackHandler in PostScanEditorScreen must invoke onCancel", cancelled.get())

        sampleImg.delete()
    }
}
