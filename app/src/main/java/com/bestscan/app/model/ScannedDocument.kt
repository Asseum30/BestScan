package com.bestscan.app.model

/**
 * قالب بيانات المستند الممسوح ضوئياً (نفس data class الذي تعلمناه في الدرس 3!)
 * يحفظ كل المعلومات التي نعرضها في الشاشة الرئيسية لتطبيق BestScan.
 */
data class ScannedDocument(
    val id: String,
    val name: String,
    val pdfPath: String,
    val thumbnailPath: String?,
    val pageCount: Int,
    val createdAt: Long,
    val scanMode: String = "مستند",
    val fileSizeBytes: Long = 0L
)
