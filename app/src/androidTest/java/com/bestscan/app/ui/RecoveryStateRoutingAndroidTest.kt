package com.bestscan.app.ui

import android.app.Application
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bestscan.app.BestScanAppHost
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.MetadataStore
import com.bestscan.app.data.StorageReadResult
import com.bestscan.app.domain.OperationErrorKind
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppThemeMode
import com.bestscan.app.i18n.stringsFor
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.viewmodel.BestScanViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/**
 * End-to-end Android instrumentation test verifying that documents with inconsistent on-disk
 * encryption/lock state ([DocumentRepository.inconsistentProtectionDocIds]) are:
 * - presented as unavailable (recovery required) in the UI,
 * - stripped of any stale session authorization grants,
 * - blocked for single-document AND batch operations while surfacing user feedback,
 * - and never lock users out of healthy documents.
 */
@RunWith(AndroidJUnit4::class)
class RecoveryStateRoutingAndroidTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun createPdf(file: File, color: Int) {
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(240, 320, 1).create())
            page.canvas.drawColor(color)
            pdf.finishPage(page)
            file.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
    }

    @Test
    fun inconsistentProtectionDoc_isBlockedAcrossPresentationSingleAndBatchRouting_whileHealthyDocRemainsUsable() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        PDFBoxResourceLoader.init(target)
        val isolatedContext = object : ContextWrapper(target) {
            override fun getFilesDir() = tmp.root
            override fun getCacheDir() = File(tmp.root, "cache").apply { mkdirs() }
        }
        val docsDir = tmp.newFolder("documents")
        val affectedPdf = File(docsDir, "affected.pdf")
        val healthyPdf = File(docsDir, "healthy.pdf")
        createPdf(affectedPdf, Color.RED)
        createPdf(healthyPdf, Color.WHITE)

        // Encrypt affectedPdf using REAL Android Keystore AES-256-GCM while metadata claims unlocked (pinHash = null)
        assertTrue(DocumentCrypto.encryptFileInPlace(affectedPdf))
        assertTrue(DocumentCrypto.isEncrypted(affectedPdf))

        val affectedDoc = ScannedDocument(
            id = "doc_inconsistent",
            name = "Broken Lock Doc",
            pdfPath = affectedPdf.absolutePath,
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 2_000L,
            pinHash = null
        )
        val healthyDoc = ScannedDocument(
            id = "doc_healthy",
            name = "Healthy Doc",
            pdfPath = healthyPdf.absolutePath,
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1_000L,
            pinHash = null
        )

        runBlocking {
            val seeded = MetadataStore(docsDir).mutateDocuments(syncBackup = true) {
                listOf(affectedDoc, healthyDoc)
            }
            assertTrue(seeded is StorageReadResult.Success)
        }

        val repo = DocumentRepository(isolatedContext)
        val app = target.applicationContext as Application
        val vm = BestScanViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(mapOf("active_doc_id" to affectedDoc.id)),
            repository = repo
        )
        vm.setLanguage(AppLanguage.EN)

        // Attempt to hold a stale session unlock grant before load completes
        vm.markUnlockedForSession(affectedDoc.id)

        val strings = stringsFor(AppLanguage.EN)
        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.LIGHT) {
                BestScanAppHost(activity = composeRule.activity, vm = vm)
            }
        }

        fun waitForCondition(label: String, timeoutMs: Long = 8_000, condition: () -> Boolean) {
            try {
                composeRule.waitUntil(timeoutMillis = timeoutMs) { condition() }
            } catch (e: Throwable) {
                throw AssertionError("Timed out waiting for: $label", e)
            }
        }

        // Wait for library load and security-state sync
        waitForCondition("libraryLoaded and affectedDoc flagged inconsistent") {
            vm.uiState.value.libraryLoaded &&
                vm.uiState.value.inconsistentProtectionDocIds.contains(affectedDoc.id)
        }

        // 1. Stale grant and restored activeDocumentId for affectedDoc must be invalidated immediately
        val stateAfterLoad = vm.uiState.value
        assertFalse(
            "Stale session grant for affected document must be revoked",
            stateAfterLoad.sessionUnlockedDocIds.contains(affectedDoc.id)
        )
        assertNull(
            "Restored activeDocumentId pointing to affected document must be cleared",
            stateAfterLoad.activeDocumentId
        )
        assertFalse(
            "Healthy document must not be flagged inconsistent",
            stateAfterLoad.inconsistentProtectionDocIds.contains(healthyDoc.id)
        )
        assertFalse(
            "New session grants for affected document must be rejected",
            vm.markUnlockedForSession(affectedDoc.id)
        )

        // 2. Presentation: scroll items into view on compact viewports (e.g., API 24 emulator)
        //    and verify affected document displays recovery badge + snackbar feedback
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Broken Lock Doc"))
        composeRule.onNodeWithText("Broken Lock Doc").assertIsDisplayed()
        composeRule.onNodeWithText(strings.recoveryRequiredBadge).assertIsDisplayed()

        // 3. Single-document UI routing: tapping affected document must NOT open viewer and must surface feedback
        composeRule.onNodeWithText("Broken Lock Doc").performClick()
        assertNull(
            "Clicking affected document must not open PdfViewerScreen",
            vm.uiState.value.activeDocumentId
        )
        waitForCondition("recovery error snackbar displayed") {
            composeRule.onAllNodesWithText(strings.errorProtectionRecoveryRequired)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // 4. Single & batch ViewModel operation routing: ALL actions touching affectedDoc are blocked
        val errors = mutableListOf<OperationErrorKind>()
        vm.renameDocument(affectedDoc.id, "Renamed Broken") { errors.add(it) }
        vm.updatePin(affectedDoc.id, "1234", onDone = {}, onError = { errors.add(it) })
        vm.deleteDocuments(setOf(affectedDoc.id, healthyDoc.id)) { errors.add(it) }
        vm.moveDocumentsToFolder(setOf(affectedDoc.id, healthyDoc.id), "folder_1") { errors.add(it) }
        vm.mergeDocuments(listOf(affectedDoc, healthyDoc), "Merged", onSuccess = {}, onError = { errors.add(it) })
        composeRule.waitForIdle()

        assertEquals(5, errors.size)
        assertTrue(errors.all { it == OperationErrorKind.PROTECTION_RECOVERY_REQUIRED })
        assertTrue("Affected PDF must remain untouched on disk", affectedPdf.isFile)
        assertTrue("Healthy PDF must not be deleted by blocked batch delete", healthyPdf.isFile)

        // 5. Switch to Files tab, verify recovery presentation there too, then filter to Healthy Doc
        //    so it is guaranteed at the top of the list (never occluded by bottom snackbar on compact screens)
        composeRule.onNodeWithText(strings.navFiles).performClick()
        waitForCondition("Files tab selected") { vm.uiState.value.selectedTab == 1 }
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Broken Lock Doc"))
        composeRule.onNodeWithText(strings.recoveryRequiredBadge).assertIsDisplayed()

        composeRule.onNodeWithText(strings.searchHint).performTextInput("Healthy")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Healthy Doc").assertIsDisplayed()
        composeRule.onNodeWithText("Healthy Doc").performClick()
        waitForCondition("Healthy Doc opened as activeDocumentId") {
            vm.uiState.value.activeDocumentId == healthyDoc.id
        }
        assertEquals(healthyDoc.id, vm.uiState.value.activeDocumentId)
    }

    @Test
    fun missingIndexRecoveryBanner_persistsAfterNewWrites_dismissesTemporarilyAndReappearsAfterRecreation() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        PDFBoxResourceLoader.init(target)
        val isolatedContext = object : ContextWrapper(target) {
            override fun getFilesDir() = tmp.root
            override fun getCacheDir() = File(tmp.root, "cache").apply { mkdirs() }
        }
        val docsDir = tmp.newFolder("documents")
        val unindexedPdf = File(docsDir, "BestScan_Pages_lost.pdf")
        createPdf(unindexedPdf, Color.LTGRAY)

        // Step 1: Load with both indexes missing -> creates persistent recovery_unindexed.json marker
        runBlocking {
            val firstBoot = DocumentRepository(isolatedContext)
            assertTrue(firstBoot.loadDocuments().isEmpty())
            assertTrue(firstBoot.hasUnindexedLibraryFiles)

            // Step 2: Create a brand-new healthy document while marker is active
            val healthyPdf = File(docsDir, "BestScan_new_healthy.pdf")
            createPdf(healthyPdf, Color.WHITE)
            val healthyDoc = ScannedDocument(
                id = "doc_new_healthy",
                name = "Fresh Healthy Doc",
                pdfPath = healthyPdf.absolutePath,
                thumbnailPath = null,
                pageCount = 1,
                createdAt = 5_000L
            )
            assertTrue(
                MetadataStore(docsDir).mutateDocuments(syncBackup = true) { listOf(healthyDoc) } is StorageReadResult.Success
            )
        }

        // Step 3: Restart app UI after new healthy write -> banner MUST still appear AND be temporarily dismissible
        val app = target.applicationContext as Application
        val vm = BestScanViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            repository = DocumentRepository(isolatedContext),
            prefs = com.bestscan.app.data.PreferencesManager(
                target,
                "test_recovery_banner_${java.util.UUID.randomUUID()}",
                syncSystemPerAppLocale = false
            )
        )
        vm.setLanguage(AppLanguage.EN)

        val strings = stringsFor(AppLanguage.EN)
        composeRule.setContent {
            BestScanTheme(language = AppLanguage.EN, themeMode = AppThemeMode.LIGHT) {
                BestScanAppHost(activity = composeRule.activity, vm = vm)
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            vm.uiState.value.libraryLoaded && vm.uiState.value.missingIndexRecoveryRequired
        }

        val expectedTitle = String.format(java.util.Locale.getDefault(), strings.missingIndexBannerTitle, 1)
        composeRule.onNodeWithText(expectedTitle).assertIsDisplayed()
        composeRule.onNodeWithText(strings.errorMissingIndexRecovery).assertIsDisplayed()
        composeRule.onNodeWithText(strings.dismiss).assertIsDisplayed()

        // Temporary dismiss hides banner for this session WITHOUT deleting recovery_unindexed.json
        composeRule.onNodeWithText(strings.dismiss).performClick()
        composeRule.waitForIdle()
        assertTrue(vm.uiState.value.recoveryNoticeDismissedForSession)
        assertTrue(composeRule.onAllNodesWithText(expectedTitle).fetchSemanticsNodes().isEmpty())
        assertTrue(File(docsDir, "recovery_unindexed.json").isFile)
        assertTrue("Preserved unindexed PDF must remain untouched", unindexedPdf.isFile)

        // Process recreation (new ViewModel instance): recovery notice automatically reappears!
        val recreatedVm = BestScanViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            repository = DocumentRepository(isolatedContext),
            prefs = com.bestscan.app.data.PreferencesManager(
                target,
                "test_recovery_banner_recreated_${java.util.UUID.randomUUID()}",
                syncSystemPerAppLocale = false
            )
        )
        composeRule.waitUntil(timeoutMillis = 5_000) {
            recreatedVm.uiState.value.libraryLoaded && recreatedVm.uiState.value.missingIndexRecoveryRequired
        }
        assertFalse(
            "Temporary dismissal must NOT persist across process recreation",
            recreatedVm.uiState.value.recoveryNoticeDismissedForSession
        )
        assertEquals(1, recreatedVm.uiState.value.unindexedRecoveryFileCount)
    }
}
