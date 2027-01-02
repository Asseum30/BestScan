package com.bestscan.app.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bestscan.app.MainActivity
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.PreferencesManager
import com.bestscan.app.data.StudioDraftStore
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.util.ScanFilter
import com.bestscan.app.viewmodel.BestScanViewModel
import com.bestscan.app.viewmodel.ScanModeRequest
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Verifies genuine Android Activity recreation (`ActivityScenario.recreate()`) on [MainActivity]
 * while using a 100% isolated [TemporaryFolder] storage root and isolated SharedPreferences so
 * real application `filesDir/documents`, `filesDir/studio_drafts`, and user preferences are never touched.
 */
@RunWith(AndroidJUnit4::class)
class StudioActivityRecreationAndroidTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: Application
    private lateinit var isolatedRoot: File
    private lateinit var isolatedContext: Context
    private lateinit var draftsDir: File
    private lateinit var fixtureDir: File
    private lateinit var prefsName: String

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(app)
        isolatedRoot = tmp.newFolder("recreate_isolated_files")
        File(isolatedRoot, "documents").mkdirs()
        draftsDir = File(isolatedRoot, "studio_drafts").apply { mkdirs() }
        fixtureDir = tmp.newFolder("recreate_fixtures")
        prefsName = "test_recreate_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        isolatedContext = object : ContextWrapper(app) {
            override fun getFilesDir(): File = isolatedRoot
            override fun getCacheDir(): File = File(isolatedRoot, "cache").apply { mkdirs() }
        }
        PreferencesManager(app, prefsName, syncSystemPerAppLocale = false)
            .setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.EN))

        MainActivity.testViewModelFactoryOverride = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                val handle: SavedStateHandle = extras.createSavedStateHandle()
                return BestScanViewModel(
                    application = app,
                    savedStateHandle = handle,
                    repository = DocumentRepository(isolatedContext),
                    prefs = PreferencesManager(app, prefsName, syncSystemPerAppLocale = false),
                    studioDraftStore = StudioDraftStore(draftsDir)
                ) as T
            }
        }
    }

    @After
    fun tearDown() {
        MainActivity.testViewModelFactoryOverride = null
        app.deleteSharedPreferences(prefsName)
    }

    private fun createValidJpeg(name: String, label: String): File {
        val out = File(fixtureDir, name)
        val bmp = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(Color.WHITE)
            drawText(label, 60f, 180f, Paint().apply { color = Color.BLACK; textSize = 36f })
        }
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        return out
    }

    @Test
    fun mainActivityRecreate_preservesActiveStudioEditsAndSelectedPageWithoutDuplicates() {
        val jpg1 = createValidJpeg("rec_p1.jpg", "Rec 1")
        val jpg2 = createValidJpeg("rec_p2.jpg", "Rec 2")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var vmRef: BestScanViewModel? = null
            composeRule.waitUntil(10_000L) {
                scenario.onActivity { act -> vmRef = act.hostViewModel }
                vmRef?.uiState?.value?.libraryLoaded == true
            }
            val vmBefore = checkNotNull(vmRef)

            scenario.onActivity { act ->
                val vm = checkNotNull(act.hostViewModel)
                vm.pendingScanMode = ScanModeRequest.DOCUMENT
                vm.handleScanResult(
                    pdfUri = null,
                    pdfPageCount = 2,
                    pageImageUris = listOf(Uri.fromFile(jpg1), Uri.fromFile(jpg2)),
                    onSuccess = { _, _, _ -> },
                    onError = {}
                )
            }
            composeRule.waitUntil(10_000L) { vmBefore.uiState.value.studioSession != null }

            val editedTitle = "RecreatedStudioDoc"
            scenario.onActivity { act ->
                val vm = checkNotNull(act.hostViewModel)
                vm.updateStudioTitle(editedTitle)
                vm.updateStudioPage(0) { it.copy(rotationDegrees = 90, filter = ScanFilter.MAGIC, pageTitle = "Cover") }
                vm.selectStudioPage(1)
            }
            // Wait purely for automatic durable persistence (no manual flush)
            composeRule.waitUntil(10_000L) {
                vmBefore.uiState.value.studioSession?.draftDurablyPersisted == true
            }
            composeRule.waitUntil(8_000L) {
                composeRule.onAllNodesWithText(editedTitle).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(editedTitle).assertIsDisplayed()

            // Trigger genuine Android Activity destruction & recreation
            scenario.recreate()

            var vmAfter: BestScanViewModel? = null
            composeRule.waitUntil(10_000L) {
                scenario.onActivity { act -> vmAfter = act.hostViewModel }
                vmAfter?.uiState?.value?.studioSession != null
            }
            composeRule.waitUntil(8_000L) {
                composeRule.onAllNodesWithText(editedTitle).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(editedTitle).assertIsDisplayed()

            val sessionAfter = checkNotNull(vmAfter?.uiState?.value?.studioSession)
            assertEquals(editedTitle, sessionAfter.currentTitle)
            assertEquals(2, sessionAfter.pages.size)
            assertEquals(1, sessionAfter.selectedPageIndex)
            assertEquals(90, sessionAfter.pages[0].rotationDegrees)
            assertEquals(ScanFilter.MAGIC, sessionAfter.pages[0].filter)
            assertEquals("Cover", sessionAfter.pages[0].pageTitle)
            assertTrue(sessionAfter.draftDurablyPersisted)

            val docsCount = runBlocking { checkNotNull(vmAfter).repository.loadDocuments().size }
            assertEquals("Activity recreation must not create premature library entries", 0, docsCount)
        }
    }
}
