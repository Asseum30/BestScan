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

/**
 * Durable, private, atomic Studio draft store under `filesDir/studio_drafts/` (excluded from
 * Android cloud backup and device transfer via `allowBackup=false`, `backup_rules.xml`, and
 * `data_extraction_rules.xml`).
 *
 * Guarantees:
 * - Atomic manifest persistence (`tmp` + `flush` + `fd.sync` + rename) so fresh scans survive
 *   genuine Android process death without duplicating entries in the document library.
 * - Locked document drafts encrypt BOTH page previews and manifest JSON via [DocumentCrypto]
 *   (AES-256-GCM) so zero protected metadata or page imagery sits in plaintext on disk.
 * - Cold-start reconciliation validates every referenced file and matches live library metadata
 *   BEFORE cleaning orphan draft directories.
 * - Explicit discard or successful commit removes `draft_manifest.json` FIRST so a discarded or
 *   committed draft can never be resurrected after an interrupted cleanup.
 */
class StudioDraftStore(
    val draftsRoot: File,
    private val crypto: FileCryptoOperations = DocumentCrypto,
    private val decryptBytesFn: (File) -> ByteArray = { DocumentCrypto.decryptToBytes(it) },
    private val writeEncryptedBytesFn: (File, ByteArray) -> Boolean = { f, b -> DocumentCrypto.writeEncryptedBytes(f, b) }
) {
    constructor(context: Context) : this(
        draftsRoot = File(context.filesDir, "studio_drafts")
    )

    companion object {
        private const val MANIFEST_NAME = "draft_manifest.json"
        private const val MANIFEST_VERSION = 1
    }

    private val manifestFile: File
        get() = File(draftsRoot, MANIFEST_NAME)

    private val lock = Any()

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
                runCatching { fos.fd.sync() }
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
            writePlainAtomic(manifestFile, json)
        }
    }

    /**
     * Deletes the active manifest FIRST (preventing any resurrection after crash),
     * then cleans up the session directory and any orphan directories in [draftsRoot].
     */
    fun clearActiveDraft(sessionDirToDelete: File? = null) = synchronized(lock) {
        runCatching { manifestFile.delete() }
        if (sessionDirToDelete != null && isInsideDraftsRoot(sessionDirToDelete)) {
            runCatching { sessionDirToDelete.deleteRecursively() }
        }
        pruneOrphanSessions(keepSessionDirName = null)
    }

    /**
     * Cold-start reconciliation: validates any persisted draft against [libraryDocs] BEFORE
     * pruning stale/orphan session directories. Never modifies `filesDir/documents` or
     * `recovery_unindexed.json`.
     */
    fun reconcileAndLoadDraft(
        libraryDocs: List<ScannedDocument>,
        unavailableDocIds: Set<String> = emptySet()
    ): PersistedStudioDraft? = synchronized(lock) {
        if (!draftsRoot.exists()) return null
        if (!manifestFile.isFile || manifestFile.length() <= 0L) {
            pruneOrphanSessions(keepSessionDirName = null)
            return null
        }

        val parsed = runCatching {
            val rawBytes = if (crypto.isEncrypted(manifestFile)) {
                decryptBytesFn(manifestFile)
            } else {
                manifestFile.readBytes()
            }
            deserializeDraft(JSONObject(String(rawBytes, Charsets.UTF_8)))
        }.getOrNull()

        if (parsed == null || !isDraftValid(parsed, libraryDocs, unavailableDocIds)) {
            runCatching { manifestFile.delete() }
            pruneOrphanSessions(keepSessionDirName = null)
            return null
        }

        pruneOrphanSessions(keepSessionDirName = parsed.sessionDir.name)
        return parsed
    }

    private fun isDraftValid(
        draft: PersistedStudioDraft,
        libraryDocs: List<ScannedDocument>,
        unavailableDocIds: Set<String>
    ): Boolean {
        if (draft.pages.isEmpty()) return false
        if (!isInsideDraftsRoot(draft.sessionDir) || !draft.sessionDir.isDirectory) return false

        // Every referenced page file must reside inside sessionDir and exist non-empty.
        for (page in draft.pages) {
            val file = page.sourceFile
            if (!isInsideDir(file, draft.sessionDir) || !file.isFile || file.length() <= 0L) {
                return false
            }
            if (draft.isLockedSource && !crypto.isEncrypted(file)) {
                return false
            }
            if (!page.signatureFilePath.isNullOrBlank()) {
                val sigFile = File(page.signatureFilePath)
                if (!isInsideDir(sigFile, draft.sessionDir) || !sigFile.isFile || sigFile.length() <= 0L) {
                    return false
                }
                if (draft.isLockedSource && !crypto.isEncrypted(sigFile)) {
                    return false
                }
            }
        }

        // If editing an existing document, verify it still exists, is not blocked, and wasn't already replaced.
        if (draft.editingExistingDocId != null) {
            if (unavailableDocIds.contains(draft.editingExistingDocId)) return false
            val doc = libraryDocs.find { it.id == draft.editingExistingDocId } ?: return false
            if (draft.sourcePdfPath != null && doc.pdfPath != draft.sourcePdfPath) return false
            if (draft.sourcePageCount > 0 && doc.pageCount != draft.sourcePageCount) return false
            if (doc.isLocked && !draft.isLockedSource) return false
        }

        return true
    }

    private fun pruneOrphanSessions(keepSessionDirName: String?) {
        val children = draftsRoot.listFiles() ?: return
        for (child in children) {
            if (child.name == MANIFEST_NAME) continue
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

    private fun writePlainAtomic(target: File, bytes: ByteArray): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val tmp = File(parent, "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                runCatching { tmp.delete() }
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
