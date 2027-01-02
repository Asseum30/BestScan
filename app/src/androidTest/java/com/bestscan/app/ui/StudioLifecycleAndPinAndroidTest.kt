package com.bestscan.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bestscan.app.BestScanAppHost
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.PinUpdateResult
import com.bestscan.app.data.PreferencesManager
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.i18n.stringsFor
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.viewmodel.BestScanViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * End-to-end Compose UI test verifying:
 * - Rotation preserves active Studio edits via ViewModel state.
 * - Backgrounding a locked editing session hides protected content immediately and prompts PIN.
 * - Cancelling PIN hides the draft securely without discarding edits, without looping PIN prompts,
 *   and without leaking the locked document title.
 * - Resuming prompts PIN again; wrong PIN keeps draft hidden; correct PIN restores all edits intact.
 */
@RunWith(AndroidJUnit4::class)
class StudioLifecycleAndPinAndroidTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var app: Application
    private lateinit var docsDir: File
    private lateinit var draftsDir: File
    private lateinit var sampleImg: File

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(app)
        docsDir = File(app.filesDir, "documents")
        draftsDir = File(app.filesDir, "studio_drafts")
        docsDir.deleteRecursively()
        draftsDir.deleteRecursively()
        PreferencesManager(app).setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.EN))

        sampleImg = File(app.cacheDir, "locked_studio_${UUID.randomUUID().toString().take(6)}.jpg")
        val bmp = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(Color.WHITE)
            drawText("Secret", 80f, 200f, Paint().apply { color = Color.BLACK; textSize = 36f })
        }
        FileOutputStream(sampleImg).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
    }

    @After
    fun tearDown() {
        sampleImg.delete()
        docsDir.deleteRecursively()
        draftsDir.deleteRecursively()
    }

    @Test
    fun lockedStudio_rotationBackgroundCancelWrongAndCorrectPin_preservesEditsAndPrivacy() {
        val repo = DocumentRepository(app)
        val lockedDoc = runBlocking {
            val created = repo.saveDocumentFromImageFiles("VaultContract", listOf(sampleImg), "PDF", false)!!
            assertTrue(repo.updateDocumentPin(created.id, "1234") is PinUpdateResult.Success)
            repo.loadDocuments().first { it.id == created.id }
        }
        val vm = BestScanViewModel(app, SavedStateHandle(), repo)
        val strings = stringsFor(AppLanguage.EN)

        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = com.bestscan.app.i18n.AppThemeMode.DARK) {
                BestScanAppHost(activity = composeRule.activity, vm = vm)
            }
        }

        // Wait for library load, authorize locked doc, and open it in Studio
        composeRule.waitUntil(8_000L) { vm.uiState.value.libraryLoaded }
        composeRule.runOnUiThread {
            vm.markUnlockedForSession(lockedDoc.id)
            vm.openDocumentInStudio(lockedDoc) {}
        }
        composeRule.waitUntil(8_000L) { vm.uiState.value.studioSession != null }
        composeRule.waitForIdle()

        // Make edits inside Studio (rename + rotate)
        val secretEditedTitle = "TopSecretEditedTitle"
        composeRule.runOnUiThread {
            vm.updateStudioTitle(secretEditedTitle)
            vm.updateStudioPage(0) { it.copy(rotationDegrees = 90) }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(secretEditedTitle).assertIsDisplayed()

        // 1. Simulate screen rotation (configuration change): Studio stays open with edits preserved!
        composeRule.runOnUiThread {
            vm.onAppBackground(isChangingConfigurations = true)
            vm.onAppForeground()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(secretEditedTitle).assertIsDisplayed()
        assertEquals(90, vm.uiState.value.studioSession!!.pages[0].rotationDegrees)

        // 2. Simulate real backgrounding: session auth clears, protected title disappears, PIN dialog prompts
        composeRule.runOnUiThread {
            vm.onAppBackground(isChangingConfigurations = false)
            vm.onAppForeground()
        }
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(strings.pinEnterTitle).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(
            "Protected title must NOT be visible before PIN authorization",
            0,
            composeRule.onAllNodesWithText(secretEditedTitle).fetchSemanticsNodes().size
        )

        // 3. Cancel PIN -> hides draft securely WITHOUT discarding edits & WITHOUT PIN prompt loop
        composeRule.onNodeWithText(strings.cancel).performClick()
        composeRule.waitForIdle()
        assertEquals(
            "PIN dialog must not loop after cancel",
            0,
            composeRule.onAllNodesWithText(strings.pinEnterTitle).fetchSemanticsNodes().size
        )
        assertEquals(
            "Protected title must remain hidden while paused",
            0,
            composeRule.onAllNodesWithText(secretEditedTitle).fetchSemanticsNodes().size
        )
        composeRule.onNodeWithText(strings.studioLockedDraftTitle).assertIsDisplayed()
        assertNotNull("Draft must still be preserved in ViewModel after PIN cancel", vm.uiState.value.studioSession)
        assertEquals(90, vm.uiState.value.studioSession!!.pages[0].rotationDegrees)

        // 4. Tap Resume -> PIN dialog appears -> enter WRONG PIN first -> stays locked
        composeRule.onNodeWithText(strings.studioResumeDraft).performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(strings.pinEnterTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(strings.pinHint).performTextInput("9999")
        composeRule.onNodeWithText(strings.ok).performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(strings.pinWrong).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, composeRule.onAllNodesWithText(secretEditedTitle).fetchSemanticsNodes().size)

        // 5. Enter CORRECT PIN -> Studio immediately restores with ALL edits intact!
        composeRule.onNodeWithText(strings.cancel).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.studioResumeDraft).performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(strings.pinEnterTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(strings.pinHint).performTextInput("1234")
        composeRule.onNodeWithText(strings.ok).performClick()
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithText(secretEditedTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(secretEditedTitle).assertIsDisplayed()
        assertEquals(90, vm.uiState.value.studioSession!!.pages[0].rotationDegrees)
    }
}
