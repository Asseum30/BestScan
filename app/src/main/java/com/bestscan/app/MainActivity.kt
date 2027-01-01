package com.bestscan.app

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.ui.screens.HomeScreen
import com.bestscan.app.ui.screens.PdfViewerScreen
import com.bestscan.app.ui.theme.BestScanTheme
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.launch

/**
 * نقطة البداية الرئيسية لتطبيق BestScan.
 * تربط بين ماسح المستندات الذكي من Google ML Kit وبين شاشات التطبيق.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val repository = DocumentRepository(applicationContext)

        setContent {
            BestScanTheme {
                BestScanApp(
                    activity = this,
                    repository = repository
                )
            }
        }
    }
}

private enum class ScanRequestType {
    DOCUMENT,
    ID_CARD
}

@Composable
private fun BestScanApp(
    activity: Activity,
    repository: DocumentRepository
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var documents by remember { mutableStateOf<List<ScannedDocument>>(emptyList()) }
    var activeDocument by remember { mutableStateOf<ScannedDocument?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var pendingScanType by remember { mutableStateOf(ScanRequestType.DOCUMENT) }

    LaunchedEffect(Unit) {
        documents = repository.loadDocuments()
    }

    // مستقبِل نتائج ماسح Google ML Kit (القص التلقائي + الفلاتر + تصدير PDF)
    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            if (scanResult != null) {
                scope.launch {
                    isBusy = true
                    val savedDoc = when (pendingScanType) {
                        ScanRequestType.ID_CARD -> {
                            val uris = scanResult.pages?.map { it.imageUri }.orEmpty()
                            repository.saveIdCardDocument(uris)
                        }

                        ScanRequestType.DOCUMENT -> {
                            val pdf = scanResult.pdf
                            if (pdf != null) {
                                repository.saveScannedPdf(
                                    sourcePdfUri = pdf.uri,
                                    pageCount = pdf.pageCount,
                                    scanMode = "مستند"
                                )
                            } else {
                                null
                            }
                        }
                    }

                    documents = repository.loadDocuments()
                    isBusy = false

                    if (savedDoc != null) {
                        activeDocument = savedDoc
                        snackbarHostState.showSnackbar("تم حفظ \"${savedDoc.name}\" بجودة عالية وبدون علامة مائية")
                    } else {
                        snackbarHostState.showSnackbar("تعذّر حفظ المستند، حاول مرة أخرى")
                    }
                }
            }
        }
    }

    fun startScanner(type: ScanRequestType) {
        pendingScanType = type

        val optionsBuilder = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setScannerMode(SCANNER_MODE_FULL)

        if (type == ScanRequestType.ID_CARD) {
            // وضع بطاقة الهوية: صورتان (الوجه الأمامي والخلفي) تدمجان تلقائياً في صفحة A4 واحدة
            optionsBuilder
                .setPageLimit(2)
                .setResultFormats(RESULT_FORMAT_JPEG)
        } else {
            // الوضع الكامل: حتى 50 صفحة مع تصدير PDF مباشر بدون علامة مائية
            optionsBuilder
                .setPageLimit(50)
                .setResultFormats(RESULT_FORMAT_PDF, RESULT_FORMAT_JPEG)
        }

        val scanner = GmsDocumentScanning.getClient(optionsBuilder.build())
        scanner.getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { error ->
                scope.launch {
                    snackbarHostState.showSnackbar(
                        "تأكد من تحديث خدمات Google Play على هاتفك: ${error.localizedMessage ?: ""}"
                    )
                }
            }
    }

    val currentDoc = activeDocument
    if (currentDoc != null) {
        PdfViewerScreen(
            document = currentDoc,
            onBack = { activeDocument = null },
            onSignDocument = { doc, sigBitmap, pageIndex ->
                scope.launch {
                    isBusy = true
                    val signed = repository.saveSignedDocument(doc, sigBitmap, pageIndex)
                    sigBitmap.recycle()
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (signed != null) {
                        activeDocument = signed
                        snackbarHostState.showSnackbar("تم إنشاء النسخة الموقّعة بنجاح")
                    }
                }
            }
        )
    } else {
        HomeScreen(
            documents = documents,
            isBusy = isBusy,
            snackbarHostState = snackbarHostState,
            onScanDocument = { startScanner(ScanRequestType.DOCUMENT) },
            onScanIdCard = { startScanner(ScanRequestType.ID_CARD) },
            onOpenDocument = { activeDocument = it },
            onRenameDocument = { doc, newName ->
                scope.launch {
                    documents = repository.renameDocument(doc.id, newName)
                    snackbarHostState.showSnackbar("تم تغيير اسم المستند")
                }
            },
            onDeleteDocument = { doc ->
                scope.launch {
                    documents = repository.deleteDocument(doc.id)
                    snackbarHostState.showSnackbar("تم حذف المستند")
                }
            },
            onMergeDocuments = { docsToMerge, mergedName ->
                scope.launch {
                    isBusy = true
                    val merged = repository.mergeDocuments(docsToMerge, mergedName)
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (merged != null) {
                        activeDocument = merged
                        snackbarHostState.showSnackbar("تم دمج ${docsToMerge.size} مستندات في ملف PDF واحد")
                    } else {
                        snackbarHostState.showSnackbar("تعذّر دمج المستندات")
                    }
                }
            }
        )
    }
}
