package com.bestscan.app.model

/**
 * قالب بيانات المستند الممسوح ضوئياً (ScannedDocument data class).
 * يدعم المجلدات والوسوم وقفل الحماية برمز PIN.
 */
data class ScannedDocument(
    val id: String,
    val name: String,
    val pdfPath: String,
    val thumbnailPath: String?,
    val pageCount: Int,
    val createdAt: Long,
    val scanMode: String = "PDF",
    val fileSizeBytes: Long = 0L,
    val folderId: String? = null,
    val tags: List<String> = emptyList(),
    val pinHash: String? = null,
    val studioSessionId: String? = null
) {
    val isLocked: Boolean
        get() = !pinHash.isNullOrBlank()
}

data class DocumentFolder(
    val id: String,
    val name: String,
    val createdAt: Long
)
