package com.bestscan.app.data

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Process
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bestscan.app.MainActivity
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.util.ScanFilter
import com.bestscan.app.viewmodel.BestScanViewModel
import com.bestscan.app.viewmodel.ScanModeRequest
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Two-phase real OS process-death driver executed ONLY by the external script
 * `scripts/verify_process_death.sh` on disposable CI emulators (`-e external_process_death_driver true`).
 *
 * Guarded by [assumeTrue] so normal `./gradlew connectedDebugAndroidTest` skips this class and
 * never touches real `filesDir/documents` or `filesDir/studio_drafts`.
 */
@RunWith(AndroidJUnit4::class)
class StudioProcessDeathDriverAndroidTest {

    private lateinit var app: Application

    companion object {
        private const val ARG_FLAG = "external_process_death_driver"
        private const val EXPECTED_TITLE = "RealOsKillRecoveredDoc"
        private const val EXPECTED_PAGE_TITLE = "VerifiedAfterKill"
        private const val FIXTURE_DIR_NAME = "process_death_driver_fixtures"
    }

    @Before
    fun requireExternalDriver() {
        val flag = InstrumentationRegistry.getArguments().getString(ARG_FLAG)
        assumeTrue("Run only via external scripts/verify_process_death.sh on a disposable emulator", flag == "true")
        app = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(app)
    }

    private fun fixtureDir(): File = File(app.filesDir, FIXTURE_DIR_NAME).apply { mkdirs() }

    private fun createValidJpeg(file: File, label: String, color: Int) {
        val bmp = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(Color.WHITE)
            drawText(label, 60f, 180f, Paint().apply { this.color = color; textSize = 36f })
        }
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
    }

    private suspend fun waitUntil(timeoutMs: Long = 12_000L, predicate: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (predicate()) return
            delay(50L)
        }
    }

    @Test
    fun phase1_stageDurableDraftWithoutManualFlush() = runBlocking {
        PreferencesManager(app).setLanguagePreference(AppLanguagePreference.Manual(AppLanguage.EN))
        val fDir = fixtureDir()
        val p1 = File(fDir, "kill_p1.jpg").also { createValidJpeg(it, "Kill P1", Color.BLUE) }
        val p2 = File(fDir, "kill_p2.jpg").also { createValidJpeg(it, "Kill P2", Color.RED) }
        File(fDir, "phase1_pid.txt").writeText(Process.myPid().toString())

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var vmRef: BestScanViewModel? = null
            waitUntil {
                scenario.onActivity { vmRef = it.hostViewModel }
                vmRef?.uiState?.value?.libraryLoaded == true
            }
            val vm = checkNotNull(vmRef)

            scenario.onActivity { act ->
                val activeVm = checkNotNull(act.hostViewModel)
                activeVm.pendingScanMode = ScanModeRequest.DOCUMENT
                activeVm.handleScanResult(
                    pdfUri = null,
                    pdfPageCount = 2,
                    pageImageUris = listOf(Uri.fromFile(p1), Uri.fromFile(p2)),
                    onSuccess = { _, _, _ -> },
                    onError = {}
                )
            }
            waitUntil { vm.uiState.value.studioSession != null }

            scenario.onActivity { act ->
                val activeVm = checkNotNull(act.hostViewModel)
                activeVm.updateStudioTitle(EXPECTED_TITLE)
                activeVm.updateStudioPage(0) {
                    it.copy(rotationDegrees = 90, filter = ScanFilter.MAGIC, pageTitle = EXPECTED_PAGE_TITLE)
                }
                activeVm.selectStudioPage(1)
            }

            // Wait purely for automatic background durability (NO explicit flush call!)
            waitUntil {
                val s = vm.uiState.value.studioSession
                s != null && s.draftDurablyPersisted && s.currentTitle == EXPECTED_TITLE && s.selectedPageIndex == 1
            }
            val session = checkNotNull(vm.uiState.value.studioSession)
            assertTrue("Draft must become durably persisted automatically without flush", session.draftDurablyPersisted)
            assertEquals("Zero library documents before final save", 0, vm.repository.loadDocuments().size)
        }
    }

    @Test
    fun phase2_verifyRecoveredInFreshProcessAndCommit() = runBlocking {
        val fDir = fixtureDir()
        val phase1Pid = File(fDir, "phase1_pid.txt").readText().trim().toInt()
        val currentPid = Process.myPid()
        assertNotEquals("Phase 2 MUST execute in a brand-new OS process after external kill", phase1Pid, currentPid)

        val expectedBytes1 = File(fDir, "kill_p1.jpg").readBytes()
        val expectedBytes2 = File(fDir, "kill_p2.jpg").readBytes()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var vmRef: BestScanViewModel? = null
            waitUntil {
                scenario.onActivity { vmRef = it.hostViewModel }
                vmRef?.uiState?.value?.libraryLoaded == true && vmRef?.uiState?.value?.studioSession != null
            }
            val vm = checkNotNull(vmRef)
            val recovered = vm.uiState.value.studioSession
            assertNotNull("Durable draft must recover automatically in MainActivity after external OS kill", recovered)
            assertEquals(EXPECTED_TITLE, recovered!!.currentTitle)
            assertEquals(2, recovered.pages.size)
            assertEquals(1, recovered.selectedPageIndex)
            assertEquals(90, recovered.pages[0].rotationDegrees)
            assertEquals(ScanFilter.MAGIC, recovered.pages[0].filter)
            assertEquals(EXPECTED_PAGE_TITLE, recovered.pages[0].pageTitle)
            assertArrayEquals(expectedBytes1, recovered.pages[0].sourceFile.readBytes())
            assertArrayEquals(expectedBytes2, recovered.pages[1].sourceFile.readBytes())
            assertEquals("No duplicate library entries before explicit Save", 0, vm.repository.loadDocuments().size)

            // Commit the recovered draft and verify exactly 1 library document and clean retirement
            val latch = CountDownLatch(1)
            val savedRef = AtomicReference<com.bestscan.app.model.ScannedDocument?>(null)
            scenario.onActivity { act ->
                checkNotNull(act.hostViewModel).completeStudioSession(
                    shareAfterSave = false,
                    onSaved = { doc, _ -> savedRef.set(doc); latch.countDown() },
                    onError = { latch.countDown() }
                )
            }
            assertTrue(latch.await(20, TimeUnit.SECONDS))
            assertNotNull("Recovered draft must commit cleanly after OS kill", savedRef.get())
            assertEquals(1, vm.repository.loadDocuments().size)
            assertEquals(2, savedRef.get()!!.pageCount)
            assertNull(vm.uiState.value.studioSession)
        }
    }
}
