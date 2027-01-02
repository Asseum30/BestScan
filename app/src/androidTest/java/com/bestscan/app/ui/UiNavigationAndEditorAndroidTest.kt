package com.bestscan.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.i18n.AppThemeMode
import com.bestscan.app.i18n.LocalAppLanguage
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.i18n.stringsFor
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.ui.screens.HomeTab
import com.bestscan.app.ui.screens.PdfViewerScreen
import com.bestscan.app.ui.screens.PostScanEditorScreen
import com.bestscan.app.ui.screens.WordExportModeDialog
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.util.StudioPageState
import com.bestscan.app.util.WordExportMode
import com.bestscan.app.viewmodel.StudioSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun createSampleJpeg(name: String): File {
        val file = File(composeRule.activity.cacheDir, name)
        val bmp = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(Color.WHITE)
            drawText("BestScan", 100f, 200f, Paint().apply { color = Color.BLACK; textSize = 36f })
        }
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        return file
    }

    @Test
    fun homeLanguageDropdown_showsAllOptionsAndSelectsExplicitLanguage() {
        val selected = AtomicReference<AppLanguagePreference?>(null)
        val strings = stringsFor(AppLanguage.EN)

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.DARK) {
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

        composeRule.onNodeWithContentDescription(strings.languageSetting).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(strings.languageAuto).assertIsDisplayed()
        composeRule.onNodeWithText(AppLanguage.AR.nativeName).assertIsDisplayed()
        composeRule.onNodeWithText(AppLanguage.FR.nativeName).assertIsDisplayed()
        composeRule.onNodeWithText(AppLanguage.TR.nativeName).assertIsDisplayed()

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
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.DARK) {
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
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.DARK) {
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
    fun postScanEditor_unsavedScan_dismissesToolFirstThenConfirmsDiscardAndShowsErrors() {
        val sampleImg = createSampleJpeg("studio_unsaved.jpg")
        val discarded = AtomicBoolean(false)
        val retried = AtomicBoolean(false)
        val strings = stringsFor(AppLanguage.EN)

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.DARK) {
                var session by remember {
                    mutableStateOf(
                        StudioSession(
                            sessionId = "s1",
                            sessionDir = composeRule.activity.cacheDir,
                            pages = listOf(StudioPageState(sourceFile = sampleImg)),
                            initialTitle = "Bill 2027",
                            scanMode = "PDF",
                            applyTimestamp = false,
                            editingExistingDocId = null,
                            canRetake = true
                        )
                    )
                }
                PostScanEditorScreen(
                    session = session,
                    errorMessage = strings.errorLowStorage,
                    onRetrySave = { retried.set(true) },
                    onUpdatePage = { idx, transform ->
                        val updated = session.pages.toMutableList()
                        updated[idx] = transform(updated[idx])
                        session = session.copy(pages = updated)
                    },
                    onApplySignature = { _, _ -> },
                    onSelectPage = { idx -> session = session.copy(selectedPageIndex = idx) },
                    onDeletePage = {},
                    onUpdateTitle = { title -> session = session.copy(currentTitle = title) },
                    onConfirmDiscard = { discarded.set(true) },
                    onRetake = {},
                    onComplete = {}
                )
            }
        }
        composeRule.waitForIdle()

        // Visible localized error banner + Retry works directly inside Studio
        composeRule.onNodeWithText(strings.errorLowStorage).assertIsDisplayed()
        composeRule.onNodeWithText(strings.retry).performClick()
        assertTrue("Retry button in Studio error banner must fire", retried.get())

        // Verify tabs and open Filter sub-tool
        composeRule.onNodeWithText(strings.studioTabMarkup).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioBrush).assertIsDisplayed()

        composeRule.onNodeWithText(strings.studioTabPage).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioPageTitle).assertIsDisplayed()

        composeRule.onNodeWithText(strings.studioTabImages).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioFilter).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioFilterMagic).assertIsDisplayed()

        // 1st Back press closes the active Filter sub-tool without showing discard confirmation
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertFalse("Closing sub-tool must not discard scan", discarded.get())

        // 2nd Back press shows localized discard confirmation for unsaved scan
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioDiscardTitle).assertIsDisplayed()

        // Choosing "Continue editing" keeps the scan intact
        composeRule.onNodeWithText(strings.studioContinueEditing).performClick()
        composeRule.waitForIdle()
        assertFalse("Continue editing must keep draft", discarded.get())

        // Close (X) button uses the same unified exit handler and shows discard confirmation
        composeRule.onNodeWithContentDescription(strings.close).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioDiscardTitle).assertIsDisplayed()

        // Confirming "Discard" invokes onConfirmDiscard
        composeRule.onNodeWithText(strings.studioDiscard).performClick()
        composeRule.waitForIdle()
        assertTrue("Confirming discard must invoke onConfirmDiscard", discarded.get())

        sampleImg.delete()
    }

    @Test
    fun postScanEditor_cleanExistingClosesDirectly_dirtyExistingConfirmsDiscard() {
        val sampleImg = createSampleJpeg("studio_existing.jpg")
        val cleanClosed = AtomicBoolean(false)
        val strings = stringsFor(AppLanguage.EN)

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.DARK) {
                var session by remember {
                    mutableStateOf(
                        StudioSession(
                            sessionId = "s-existing",
                            sessionDir = composeRule.activity.cacheDir,
                            pages = listOf(StudioPageState(sourceFile = sampleImg, sourcePageIndex = 0)),
                            initialTitle = "Existing Doc",
                            currentTitle = "Existing Doc",
                            scanMode = "PDF",
                            applyTimestamp = false,
                            editingExistingDocId = "doc-existing",
                            sourcePdfPath = "/tmp/existing.pdf",
                            sourcePageCount = 1,
                            canRetake = false
                        )
                    )
                }
                PostScanEditorScreen(
                    session = session,
                    onUpdatePage = { idx, transform ->
                        val updated = session.pages.toMutableList()
                        updated[idx] = transform(updated[idx])
                        session = session.copy(pages = updated)
                    },
                    onApplySignature = { _, _ -> },
                    onSelectPage = {},
                    onDeletePage = {},
                    onUpdateTitle = { session = session.copy(currentTitle = it) },
                    onConfirmDiscard = { cleanClosed.set(true) },
                    onRetake = {},
                    onComplete = {}
                )
            }
        }
        composeRule.waitForIdle()

        // Clean unchanged existing document closes directly on Back without confirmation dialog
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertTrue("Unchanged existing document must close directly", cleanClosed.get())

        // Reset flag, make a visual edit (Rotate), and verify Back now asks for discard confirmation
        cleanClosed.set(false)
        composeRule.onNodeWithText(strings.studioRotate).performClick()
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertFalse("Modified existing document must not close without confirmation", cleanClosed.get())
        composeRule.onNodeWithText(strings.studioDiscardTitle).assertIsDisplayed()

        sampleImg.delete()
    }
}
