# BestScan 📄✨

**Free, Open-Source Android Document Scanner** built with **Kotlin, Jetpack Compose, PdfBox-Android, Tesseract4Android, and Google ML Kit** — ad-free and with zero forced watermarks.

---

## Key Features

### Multi-Language & Modern UI
- **6 Built-in Languages** with live switching & automatic RTL/LTR layout:
  **English (`en`) • العربية (`ar`) • Français (`fr`) • Deutsch (`de`) • Español (`es`) • Türkçe (`tr`)**
- **4-Tab Navigation (`Home`, `Files`, `Tools`, `Me`)** with **Dark / Light / System** themes.

### Scanning, OCR & Conversion
- **Smart Document Scan (Google ML Kit):** Auto edge detection, perspective correction, shadow/finger removal, enhancement filters, multi-page scanning (up to 50 pages).
- **ID Cards (2-in-1 A4)** & **Collage (2–4 photos on A4):** Uses true ISO A4 dimensions (`595 × 842` PDF points) with high-resolution embedded images.
- **Lossless PDF Editing (PdfBox-Android):** Merge PDFs, reorder/delete/extract pages, append pages, add e-signature, custom Unicode watermark, and timestamp — **preserving original selectable text and vectors** instead of flattening pages to bitmaps.
- **Dual-Engine Local OCR:**
  - **Arabic OCR (Offline):** Powered by **Tesseract4Android** with bundled `tessdata_fast/ara.traineddata` (~1.4 MB).
  - **Latin OCR (EN/FR/DE/ES/TR):** Powered by on-device **Google ML Kit Text Recognition**.
- **Exports & Smart Share:** PDF, JPG images, auto-split Long Images (never silently drops pages), RTL-aware Microsoft Word (`.docx`) with XML 1.0 sanitization, formula-injection-safe Excel (`.csv`), Save to Gallery / Downloads, Direct Print (`PrintManager`), and QR/Barcode Scanner.

### Security & Privacy Architecture
- **Centralized PIN Lock:** Salted `PBKDF2WithHmacSHA256` (65,536 iterations) with persistent exponential attempt delays; enforced across every action (view, share, print, OCR, export, edit, rename, move, delete, multi-select, and lock changes). Derived documents inherit the lock automatically.
- **Encrypted Storage for Locked Documents:** Locked PDFs and their thumbnails are encrypted on disk with a hardware-backed **Android Keystore AES-256-GCM** key. *(Note: if you forget a document's PIN, it cannot be recovered.)*
- **Backup Hardening:** `allowBackup="false"` with explicit Android `backup_rules` and `data_extraction_rules` excluding all documents and preferences.
- **Crash-Safe Metadata:** Atomic temp-file + `fsync` + rename writes with `.bak` recovery, `Mutex` serialization, and overwrite refusal if both primary and backup fail to parse.

---

## Important Requirements & Connectivity Transparency
- **Not strictly zero-network on first run:** BestScan itself makes **zero network requests** and has **no backend server**; all documents stay locally on your device. However, the scanner UI and QR scanner rely on **Google Play Services** (`play-services-mlkit-document-scanner` and `play-services-code-scanner`), which merge `INTERNET` and `ACCESS_NETWORK_STATE` permissions so Google Play Services can download its on-device ML models once if not yet cached on the device. After models are cached, scanning, Arabic/Latin OCR, editing, and exporting work offline.
- **Storage Permission on Android 7–9 (API 24–28):** `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion="28"`) is requested at runtime only when saving exports to Gallery or Downloads on Android 7–9. Android 10+ uses scoped `MediaStore` without storage permission.
- See [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for full details.

---

## Signing Release Builds (CI / Local)
Release builds use a PKCS12 keystore configured strictly via environment variables / GitHub Actions Secrets (never committed to git):
- `KEYSTORE_BASE64` (base64-encoded `.p12` keystore)
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

---

## License
BestScan is licensed under the **Apache License 2.0** — see [LICENSE](LICENSE) for details.

---

## العربية — نبذة سريعة
**BestScan** تطبيق أندرويد مجاني ومفتوح المصدر (برخصة Apache 2.0) لمسح المستندات وتحويلها إلى PDF وWord (بدعم RTL للعربية) وExcel وصور، مع **OCR عربي أوفلاين (Tesseract)**، وتعديل PDF بدون فقدان النصوص (`PdfBox-Android`)، وتشفير المستندات المقفولة عبر **Android Keystore (AES-256-GCM)** ورمز PIN مشفّر بـ `PBKDF2`. لا يرسل التطبيق مستنداتك لأي خادم خارجي، ويتطلب فقط خدمات Google Play لتشغيل الماسح الضوئي وماسح QR.
