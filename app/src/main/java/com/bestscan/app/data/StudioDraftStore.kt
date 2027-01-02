package com.bestscan.app.data

import android.content.Context
import android.graphics.Bitmap
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.DrawStroke
import com.bestscan.app.util.FileCryptoOperations
import com.bestscan.app.util.NormalizedCropRect
import com.bestscan.app.util.ScanFilter
import com.bestscan.app.util.StudioPageState
import com.bestscan.app.util.TextOverlay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

data class PersistedStudioDraft(
    val sessionId: String,
    val sessionDir: File,
    val initialTitle: String,
    val currentTitle: String,
    val scanMode: String,
    val applyTimestamp: Boolean,
    val editingExistingDocId: String?,
    val sourcePdfPath: String?,
    val sourcePageCount: Int,
    val canRetake: Boolean,
    val selectedPageIndex: Int,
    val isLockedSource: Boolean,
    val pages: List<StudioPageState>
)

enum class DraftReconcileOutcomeKind {
    NONE,
    LOADED,
    TEMPORARILY_UNAVAILABLE,
    INVALID_QUARANTINED,
    PROVEN_RETIRED
}

/**
 * Durable, private, atomic Studio draft store under `filesDir/studio_drafts/` (excluded from
 * Android cloud backup and device transfer via `allowBackup=false`, `backup_rules.xml`, and
 * `data_extraction_rules.xml`).
 *
 * Guarantees:
 * - Atomic manifest persistence (`tmp` + `flush` + `fd.sync` + reversible atomic rename) so fresh
 *   scans survive genuine Android process death without duplicating entries in the document library.
 * - Locked document drafts encrypt BOTH page previews and manifest JSON via [DocumentCrypto]
 *   (AES-256-GCM) so zero protected metadata or page imagery sits in plaintext on disk.
 * - Cold-start reconciliation distinguishes:
 *   1. Transient I/O / crypto unavailability or untrusted/missing library metadata or pending
 *      document protection recovery -> keeps locked content inaccessible and retains manifest +
 *      encrypted files on disk for later retry.
 *   2. Invalid/corrupted manifest or missing draft artifacts -> isolates the unrecoverable manifest
 *      in a private `quarantine/` directory without blindly deleting unrelated sessions (and
 *      immediately deletes any unencrypted page/signature file violating locked-draft protection).
 *   3. Proven retirement (target document deleted/replaced in a trusted library, or explicit
 *      discard) -> removes manifest and retires the obsolete session directory cleanly.
 * - Explicit discard or successful commit removes `draft_manifest.json` FIRST so a discarded or
 *   committed draft can never be resurrected after an interrupted cleanup.
 */
class StudioDraftStore(
    val draftsRoot: File,
    private val crypto: FileCryptoOperations = DocumentCrypto,
    private val decryptBytesFn: (File) -> ByteArray = { DocumentCrypto.decryptToBytes(it) },
    private val writeEncryptedBytesFn: (File, ByteArray) -> Boolean = { f, b -> DocumentCrypto.writeEncryptedBytes(f, b) },
    private val writePlainBytesFn: ((File, ByteArray) -> Boolean)? = null
) {
    constructor(context: Context) : this(
        draftsRoot = File(context.filesDir, "studio_drafts")
    )

    companion object {
        private const val MANIFEST_NAME = "draft_manifest.json"
        private const val QUARANTINE_DIR_NAME = "quarantine"
        private const val MANIFEST_VERSION = 1
    }

    private val manifestFile: File
        get() = File(draftsRoot, MANIFEST_NAME)

    private val quarantineDir: File
        get() = File(draftsRoot, QUARANTINE_DIR_NAME)

    private val lock = Any()

    @Volatile
    var lastReconcileOutcome: DraftReconcileOutcomeKind = DraftReconcileOutcomeKind.NONE
        private set

    fun hasPendingManifest(): Boolean = synchronized(lock) {
        manifestFile.isFile
    }

    fun createSessionDir(prefix: String): File {
        if (!draftsRoot.exists()) draftsRoot.mkdirs()
        return File(draftsRoot, "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(10)}").apply {
            mkdirs()
        }
    }

    /**
     * Persists a signature bitmap as a PNG inside [sessionDir], encrypting in place if [encrypt] is true.
     */
    fun persistSignatureBitmap(
        sessionDir: File,
        pageId: String,
        bitmap: Bitmap,
        encrypt: Boolean
    ): File? {
        if (!sessionDir.exists() && !sessionDir.mkdirs()) return null
        val target = File(sessionDir, "sig_${pageId.take(12)}_${UUID.randomUUID().toString().take(6)}.png")
        return try {
            FileOutputStream(target).use { fos ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                    throw IOException("Failed to compress signature PNG")
                }
                fos.flush()
                fos.fd.sync()
            }
            if (!target.isFile || target.length() <= 0L) {
                runCatching { target.delete() }
                return null
            }
            if (encrypt) {
                if (!crypto.encryptFileInPlace(target) || !crypto.isEncrypted(target)) {
                    runCatching { target.delete() }
                    return null
                }
            }
            target
        } catch (_: Exception) {
            runCatching { target.delete() }
            null
        }
    }

    /**
     * Atomically writes the active draft manifest. When [draft.isLockedSource] is true,
     * encrypts the manifest with AES-256-GCM so locked titles and annotations are never plaintext.
     */
    fun saveManifest(draft: PersistedStudioDraft): Boolean = synchronized(lock) {
        if (draft.pages.isEmpty()) return false
        if (!draftsRoot.exists() && !draftsRoot.mkdirs()) return false
        val json = serializeDraft(draft).toString().toByteArray(Charsets.UTF_8)
        return if (draft.isLockedSource) {
            writeEncryptedBytesFn(manifestFile, json)
        } else {
            val writer = writePlainBytesFn ?: ::writePlainAtomic
            writer(manifestFile, json)
        }
    }

    /**
     * Deliberate discard / committed cleanup: deletes the active manifest FIRST (preventing any
     * resurrection after crash), then cleans up the session directory and orphan directories.
     */
    fun clearActiveDraft(sessionDirToDelete: File? = null) = synchronized(lock) {
        runCatching { manifestFile.delete() }
        if (sessionDirToDelete != null && isInsideDraftsRoot(sessionDirToDelete)) {
            runCatching { sessionDirToDelete.deleteRecursively() }
        }
        pruneOrphanSessions(keepSessionDirName = null)
        lastReconcileOutcome = DraftReconcileOutcomeKind.NONE
    }

    /**
     * Cold-start reconciliation: validates any persisted draft against [libraryDocs] BEFORE
     * pruning stale/orphan session directories. Never modifies `filesDir/documents` or
     * `recovery_unindexed.json`.
     *
     * Never deletes a potentially live draft solely because a manifest read, decryption,
     * library metadata check, or security-state check temporarily failed.
     */
    fun reconcileAndLoadDraft(
        libraryDocs: List<ScannedDocument>,
        unavailableDocIds: Set<String> = emptySet(),
        libraryTrusted: Boolean = true
    ): PersistedStudioDraft? = synchronized(lock) {
        if (!draftsRoot.exists()) {
            lastReconcileOutcome = DraftReconcileOutcomeKind.NONE
            return null
        }
        if (!manifestFile.exists()) {
            pruneOrphanSessions(keepSessionDirName = null)
            lastReconcileOutcome = DraftReconcileOutcomeKind.NONE
            return null
        }
        if (!manifestFile.isFile || manifestFile.length() <= 0L) {
            quarantineManifest("empty_or_invalid")
            lastReconcileOutcome = DraftReconcileOutcomeKind.INVALID_QUARANTINED
            return null
        }

        // Step 1: Read/decrypt manifest bytes. Transient I/O or crypto failures MUST preserve the
        // manifest and all encrypted draft files on disk while keeping locked content hidden.
        val rawBytes: ByteArray = try {
            if (crypto.isEncrypted(manifestFile)) {
                decryptBytesFn(manifestFile)
            } else {
                manifestFile.readBytes()
            }
        } catch (_: IOException) {
            lastReconcileOutcome = DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE
            return null
        } catch (_: java.security.GeneralSecurityException) {
            lastReconcileOutcome = DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE
            return null
        } catch (_: SecurityException) {
            lastReconcileOutcome = DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE
            return null
        } catch (_: IllegalStateException) {
            lastReconcileOutcome = DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE
            return null
        }

        // Step 2: Parse JSON structure. Malformed/corrupt JSON is quarantined without wiping sessions.
        val parsed: PersistedStudioDraft = try {
            deserializeDraft(JSONObject(String(rawBytes, Charsets.UTF_8)))
        } catch (_: org.json.JSONException) {
            quarantineManifest("corrupt_json")
            lastReconcileOutcome = DraftReconcileOutcomeKind.INVALID_QUARANTINED
            return null
        } catch (_: IllegalArgumentException) {
            quarantineManifest("invalid_fields")
            lastReconcileOutcome = DraftReconcileOutcomeKind.INVALID_QUARANTINED
            return null
        }

        // Step 3: Validate draft directory, page files, and encryption invariants.
        when (validateDraftFiles(parsed)) {
            FileValidationResult.VALID -> Unit
            FileValidationResult.INVALID_STRUCTURE -> {
                quarantineManifest("invalid_structure")
                lastReconcileOutcome = DraftReconcileOutcomeKind.INVALID_QUARANTINED
                return null
            }
            FileValidationResult.PLAINTEXT_LEAK_REMOVED -> {
                // Sensitive unencrypted files inside a locked draft were purged; isolate broken manifest.
                quarantineManifest("unencrypted_locked_artifact")
                lastReconcileOutcome = DraftReconcileOutcomeKind.INVALID_QUARANTINED
                return null
            }
        }

        // Step 4: Validate against library metadata. If library metadata is missing/corrupted/untrusted,
        // NEVER delete the draft — keep it retained for retry once library recovery succeeds.
        if (!libraryTrusted) {
            lastReconcileOutcome = DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE
            return null
        }

        if (parsed.editingExistingDocId != null) {
            // If the target doc is temporarily blocked for protection recovery, keep the encrypted draft
            // inaccessible AND intact on disk rather than destroying it.
            if (unavailableDocIds.contains(parsed.editingExistingDocId)) {
                lastReconcileOutcome = DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE
                return null
            }
            val doc = libraryDocs.find { it.id == parsed.editingExistingDocId }
            if (doc == null) {
                // Proven retirement: document no longer exists in a trusted library.
                retireDraft(parsed.sessionDir)
                lastReconcileOutcome = DraftReconcileOutcomeKind.PROVEN_RETIRED
                return null
            }
            val alreadyReplaced = doc.studioSessionId == parsed.sessionId ||
                (parsed.sourcePdfPath != null && doc.pdfPath != parsed.sourcePdfPath) ||
                (parsed.sourcePageCount > 0 && doc.pageCount != parsed.sourcePageCount)
            if (alreadyReplaced) {
                // Proven retirement: document edit already committed or moved to a newer revision.
                retireDraft(parsed.sessionDir)
                lastReconcileOutcome = DraftReconcileOutcomeKind.PROVEN_RETIRED
                return null
            }
            if (doc.isLocked && !parsed.isLockedSource) {
                // Security protection: target document is now locked, so retire any plaintext draft.
                retireDraft(parsed.sessionDir)
                lastReconcileOutcome = DraftReconcileOutcomeKind.INVALID_QUARANTINED
                return null
            }
        } else {
            // New scan draft: check durable operation identity (studioSessionId) strictly.
            // Never infer identity from shared title, timestamps, or page count.
            val alreadyCommitted = parsed.sessionId.isNotBlank() &&
                libraryDocs.any { it.studioSessionId == parsed.sessionId }
            if (alreadyCommitted) {
                retireDraft(parsed.sessionDir)
                lastReconcileOutcome = DraftReconcileOutcomeKind.PROVEN_RETIRED
                return null
            }
        }

        pruneOrphanSessions(keepSessionDirName = parsed.sessionDir.name)
        lastReconcileOutcome = DraftReconcileOutcomeKind.LOADED
        return parsed
    }

    private enum class FileValidationResult {
        VALID,
        INVALID_STRUCTURE,
        PLAINTEXT_LEAK_REMOVED
    }

    private fun validateDraftFiles(draft: PersistedStudioDraft): FileValidationResult {
        if (draft.pages.isEmpty()) return FileValidationResult.INVALID_STRUCTURE
        if (!isInsideDraftsRoot(draft.sessionDir) || !draft.sessionDir.isDirectory) {
            return FileValidationResult.INVALID_STRUCTURE
        }
        var plaintextLeakFound = false
        for (page in draft.pages) {
            val file = page.sourceFile
            if (!isInsideDir(file, draft.sessionDir) || !file.isFile || file.length() <= 0L) {
                return FileValidationResult.INVALID_STRUCTURE
            }
            if (draft.isLockedSource && !crypto.isEncrypted(file)) {
                runCatching { file.delete() }
                plaintextLeakFound = true
            }
            if (!page.signatureFilePath.isNullOrBlank()) {
                val sigFile = File(page.signatureFilePath)
                if (!isInsideDir(sigFile, draft.sessionDir) || !sigFile.isFile || sigFile.length() <= 0L) {
                    return FileValidationResult.INVALID_STRUCTURE
                }
                if (draft.isLockedSource && !crypto.isEncrypted(sigFile)) {
                    runCatching { sigFile.delete() }
                    plaintextLeakFound = true
                }
            }
        }
        return if (plaintextLeakFound) FileValidationResult.PLAINTEXT_LEAK_REMOVED else FileValidationResult.VALID
    }

    private fun retireDraft(sessionDir: File) {
        runCatching { manifestFile.delete() }
        if (isInsideDraftsRoot(sessionDir)) {
            runCatching { sessionDir.deleteRecursively() }
        }
        pruneOrphanSessions(keepSessionDirName = null)
    }

    private fun quarantineManifest(reason: String) {
        if (!manifestFile.exists()) return
        runCatching {
            if (!quarantineDir.exists()) quarantineDir.mkdirs()
            val target = File(
                quarantineDir,
                "${reason}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.bad"
            )
            if (!manifestFile.renameTo(target)) {
                manifestFile.delete()
            }
        }.onFailure {
            runCatching { manifestFile.delete() }
        }
    }

    private fun pruneOrphanSessions(keepSessionDirName: String?) {
        val children = draftsRoot.listFiles() ?: return
        for (child in children) {
            if (child.name == MANIFEST_NAME) continue
            if (child.name == QUARANTINE_DIR_NAME) continue
            if (keepSessionDirName != null && child.name == keepSessionDirName) continue
            runCatching { child.deleteRecursively() }
        }
    }

    private fun isInsideDraftsRoot(candidate: File): Boolean = isInsideDir(candidate, draftsRoot)

    private fun isInsideDir(candidate: File, parent: File): Boolean = try {
        val parentPath = parent.canonicalPath
        val childPath = candidate.canonicalPath
        childPath == parentPath || childPath.startsWith(parentPath + File.separator)
    } catch (_: Exception) {
        false
    }

    internal fun writePlainAtomic(target: File, bytes: ByteArray): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val tmp = File(parent, "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                // Reversible backup-swap fallback so the previous manifest is never truncated on failure
                val origBackup = File(parent, "${target.name}.${UUID.randomUUID().toString().take(8)}.orig.tmp")
                if (target.exists() && !target.renameTo(origBackup)) {
                    throw IOException("Failed to preserve previous ${target.name} before swap")
                }
                if (!tmp.renameTo(target)) {
                    if (origBackup.exists()) {
                        origBackup.renameTo(target)
                    }
                    throw IOException("Failed to swap ${tmp.name} into ${target.name}")
                }
                if (origBackup.exists()) {
                    runCatching { origBackup.delete() }
                }
            }
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun serializeDraft(draft: PersistedStudioDraft): JSONObject {
        val pagesArr = JSONArray()
        draft.pages.forEach { page ->
            val cropObj = JSONObject().apply {
                put("l", page.cropRect.left.toDouble())
                put("t", page.cropRect.top.toDouble())
                put("r", page.cropRect.right.toDouble())
                put("b", page.cropRect.bottom.toDouble())
            }
            val strokesArr = JSONArray()
            page.strokes.forEach { stroke ->
                val ptsArr = JSONArray()
                stroke.points.forEach { (x, y) ->
                    ptsArr.put(JSONArray().apply {
                        put(x.toDouble())
                        put(y.toDouble())
                    })
                }
                strokesArr.put(
                    JSONObject().apply {
                        put("points", ptsArr)
                        put("color", stroke.colorArgb)
                        put("width", stroke.widthFraction.toDouble())
                        put("eraser", stroke.isEraser)
                    }
                )
            }
            val overlaysArr = JSONArray()
            page.textOverlays.forEach { ov ->
                overlaysArr.put(
                    JSONObject().apply {
                        put("text", ov.text)
                        put("x", ov.xFraction.toDouble())
                        put("y", ov.yFraction.toDouble())
                        put("color", ov.colorArgb)
                        put("size", ov.sizeFraction.toDouble())
                    }
                )
            }
            pagesArr.put(
                JSONObject().apply {
                    put("id", page.id)
                    put("fileName", page.sourceFile.name)
                    if (page.sourcePageIndex != null) put("sourcePageIndex", page.sourcePageIndex)
                    put("filter", page.filter.name)
                    put("rotation", page.rotationDegrees)
                    put("crop", cropObj)
                    put("strokes", strokesArr)
                    put("overlays", overlaysArr)
                    if (!page.signatureFilePath.isNullOrBlank()) {
                        put("signatureFileName", File(page.signatureFilePath).name)
                    }
                    if (!page.watermarkText.isNullOrBlank()) put("watermark", page.watermarkText)
                    if (!page.pageTitle.isNullOrBlank()) put("pageTitle", page.pageTitle)
                }
            )
        }

        return JSONObject().apply {
            put("version", MANIFEST_VERSION)
            put("sessionId", draft.sessionId)
            put("sessionDirName", draft.sessionDir.name)
            put("initialTitle", draft.initialTitle)
            put("currentTitle", draft.currentTitle)
            put("scanMode", draft.scanMode)
            put("applyTimestamp", draft.applyTimestamp)
            if (draft.editingExistingDocId != null) put("editingExistingDocId", draft.editingExistingDocId)
            if (draft.sourcePdfPath != null) put("sourcePdfPath", draft.sourcePdfPath)
            put("sourcePageCount", draft.sourcePageCount)
            put("canRetake", draft.canRetake)
            put("selectedPageIndex", draft.selectedPageIndex)
            put("isLockedSource", draft.isLockedSource)
            put("pages", pagesArr)
        }
    }

    private fun deserializeDraft(obj: JSONObject): PersistedStudioDraft {
        val dirName = obj.getString("sessionDirName")
        val sessionDir = File(draftsRoot, dirName)
        val pagesArr = obj.getJSONArray("pages")
        val pages = mutableListOf<StudioPageState>()

        for (i in 0 until pagesArr.length()) {
            val p = pagesArr.getJSONObject(i)
            val fileName = p.getString("fileName")
            val cropObj = p.optJSONObject("crop")
            val crop = if (cropObj != null) {
                NormalizedCropRect(
                    left = cropObj.optDouble("l", 0.0).toFloat(),
                    top = cropObj.optDouble("t", 0.0).toFloat(),
                    right = cropObj.optDouble("r", 1.0).toFloat(),
                    bottom = cropObj.optDouble("b", 1.0).toFloat()
                ).clamped()
            } else {
                NormalizedCropRect()
            }

            val strokes = mutableListOf<DrawStroke>()
            val strokesArr = p.optJSONArray("strokes")
            if (strokesArr != null) {
                for (si in 0 until strokesArr.length()) {
                    val sObj = strokesArr.getJSONObject(si)
                    val ptsArr = sObj.getJSONArray("points")
                    val pts = mutableListOf<Pair<Float, Float>>()
                    for (pi in 0 until ptsArr.length()) {
                        val pt = ptsArr.getJSONArray(pi)
                        pts.add(pt.getDouble(0).toFloat() to pt.getDouble(1).toFloat())
                    }
                    strokes.add(
                        DrawStroke(
                            points = pts,
                            colorArgb = sObj.getInt("color"),
                            widthFraction = sObj.optDouble("width", 0.016).toFloat(),
                            isEraser = sObj.optBoolean("eraser", false)
                        )
                    )
                }
            }

            val overlays = mutableListOf<TextOverlay>()
            val overlaysArr = p.optJSONArray("overlays")
            if (overlaysArr != null) {
                for (oi in 0 until overlaysArr.length()) {
                    val oObj = overlaysArr.getJSONObject(oi)
                    overlays.add(
                        TextOverlay(
                            text = oObj.getString("text"),
                            xFraction = oObj.optDouble("x", 0.5).toFloat(),
                            yFraction = oObj.optDouble("y", 0.25).toFloat(),
                            colorArgb = oObj.optInt("color", 0xFF0F172A.toInt()),
                            sizeFraction = oObj.optDouble("size", 0.040).toFloat()
                        )
                    )
                }
            }

            val sigName = p.optString("signatureFileName", "").ifBlank { null }
            val sigPath = sigName?.let { File(sessionDir, it).absolutePath }
            val filter = runCatching { ScanFilter.valueOf(p.optString("filter", ScanFilter.ORIGINAL.name)) }
                .getOrDefault(ScanFilter.ORIGINAL)

            pages.add(
                StudioPageState(
                    id = p.optString("id", UUID.randomUUID().toString()),
                    sourceFile = File(sessionDir, fileName),
                    sourcePageIndex = if (p.has("sourcePageIndex")) p.getInt("sourcePageIndex") else null,
                    filter = filter,
                    rotationDegrees = p.optInt("rotation", 0),
                    cropRect = crop,
                    strokes = strokes,
                    textOverlays = overlays,
                    signatureBitmap = null,
                    signatureFilePath = sigPath,
                    watermarkText = p.optString("watermark", "").ifBlank { null },
                    pageTitle = p.optString("pageTitle", "").ifBlank { null }
                )
            )
        }

        return PersistedStudioDraft(
            sessionId = obj.getString("sessionId"),
            sessionDir = sessionDir,
            initialTitle = obj.getString("initialTitle"),
            currentTitle = obj.optString("currentTitle", obj.getString("initialTitle")),
            scanMode = obj.optString("scanMode", "PDF"),
            applyTimestamp = obj.optBoolean("applyTimestamp", false),
            editingExistingDocId = obj.optString("editingExistingDocId", "").ifBlank { null },
            sourcePdfPath = obj.optString("sourcePdfPath", "").ifBlank { null },
            sourcePageCount = obj.optInt("sourcePageCount", pages.size),
            canRetake = obj.optBoolean("canRetake", false),
            selectedPageIndex = obj.optInt("selectedPageIndex", 0).coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
            isLockedSource = obj.optBoolean("isLockedSource", false),
            pages = pages
        )
    }
}
