# Privacy Policy — BestScan

**Last updated:** 2027-01-01

## 1. Summary
BestScan is designed for local, private document scanning. **We do not operate servers, do not collect accounts or analytics, do not display ads, and never upload your scanned documents, photos, OCR text, or PINs.**

## 2. Data Stored Locally on Your Device
- **Scanned Documents & Thumbnails:** Stored inside BestScan's private app storage (`files/documents/`). When a document is locked with a PIN, both the PDF and its thumbnail are encrypted locally using an Android Keystore AES-256-GCM key.
- **Document PINs:** Stored only as a salted `PBKDF2-HMAC-SHA256` hash (65,536 iterations). We cannot view or recover forgotten PINs.
- **Temporary Cache Files:**
  - **Decrypted working copies (`cache/decrypted_tmp/`):** Created only while viewing, editing, exporting, or printing an encrypted document. They are deleted immediately when the viewer closes, when printing/exporting finishes, on any operation failure, and wiped completely on app startup (including after crashes).
  - **Temporary shared files (`cache/share_tmp/`):** Created only when you explicitly invoke Share (PDF, JPG, Long Image, Word `.docx`, or Excel `.csv`). Sharing never writes a copy to the public Gallery unless you explicitly select a Save to Gallery action. Incomplete files are deleted immediately on failure, and expired files older than 30 minutes are automatically purged when returning to the app or on startup while preserving temporary read access for receiving apps.
- **Screen & Clipboard Protection:**
  - While viewing locked documents or entering PINs, BestScan enables Android `FLAG_SECURE` to mask Recent Apps previews and prevent screenshots/screen recording.
  - Extracted OCR text is kept strictly in memory (never written to Android saved instance state) and cleared when background authorization expires. Copying OCR text marks clipboard entries as sensitive (`EXTRA_IS_SENSITIVE`) on Android 13+.
- **Backups Disabled:** `android:allowBackup="false"` and Android 12+ `data_extraction_rules` exclude BestScan files and preferences from cloud backup and device transfer.

## 3. Permissions & Third-Party Libraries
- **Camera / Document Scanner & QR Scanner (Google Play Services ML Kit):** Scanning and QR reading invoke Google Play Services on-device modules. Google Play Services libraries merge `INTERNET` and `ACCESS_NETWORK_STATE` permissions solely so Play Services can download the on-device ML scanner/barcode modules once if missing on your device. Google's handling of Play Services module downloads is governed by Google's Privacy Policy.
- **Arabic OCR (Tesseract4Android):** Runs 100% offline using the bundled `ara.traineddata` model inside the app.
- **Storage (`WRITE_EXTERNAL_STORAGE`, Android 7–9 only):** Requested only when you explicitly choose to save exported images, long images, or PDFs to your device's public Gallery or Downloads folder on Android 7–9 (`maxSdkVersion="28"`). Sharing alone never requests storage permissions.

## 4. Sharing & Exports
Documents leave BestScan **only** when you explicitly choose to Share, Print, or Save to Gallery/Downloads.

---

# سياسة الخصوصية — BestScan

**تاريخ التحديث:** 2027-01-01

- **لا توجد خوادم أو تتبع أو إعلانات:** لا يجمع BestScan أي بيانات شخصية ولا يرفع مستنداتك أو صورك أو نصوص OCR أو رموز PIN لأي خادم خارجي.
- **التخزين المحلي والتشفير:** تُحفظ جميع المستندات محلياً داخل الذاكرة الخاصة للتطبيق، وتُشفَّر المستندات المقفولة ومصغراتها بمفتاح **Android Keystore (AES-256-GCM)**، ويُحفظ رمز الـ PIN مشفراً بـ `PBKDF2-HMAC-SHA256` فقط (لا يمكن استرجاع رمز PIN المنسي). كما تم تعطيل النسخ الاحتياطي السحابي التلقائي (`allowBackup="false"`).
- **إدارة الملفات المؤقتة والمشاركة:**
  - تُحذف النسخ المؤقتة المفكوك تشفيرها (`cache/decrypted_tmp/`) فور إغلاق العارض أو انتهاء الطباعة/التصدير أو عند أي فشل، كما تُمسح بالكامل عند بدء تشغيل التطبيق.
  - تُحفظ ملفات المشاركة (`cache/share_tmp/`) في الذاكرة المؤقتة الخاصة فقط (بما في ذلك مشاركة الصورة الطويلة التي لا تحفظ نسخة في المعرض العام أبداً إلا عند اختيار «حفظ كصورة طويلة بالمعرض» صراحةً)، وتُحذف الملفات المنتهية تلقائياً بعد 30 دقيقة للحفاظ على وصول التطبيق المُستقبِل للمشاركة دون تراكم.
- **حماية الشاشة والحافظة:** يتم تفعيل `FLAG_SECURE` أثناء عرض المستندات المقفولة وإدخال رمز PIN لحجب معاينة التطبيقات الأخيرة ومنع لقطات الشاشة، ولا تُخزَّن نصوص OCR في حالة النظام المحفوظة (`rememberSaveable`)، وتُوسَم نصوص OCR المنسوخة كـ «حساسة» على أندرويد 13+.
- **خدمات Google Play:** يعتمد الماسح الضوئي وماسح QR على وحدات **Google Play Services ML Kit** التي قد تستخدم إذن الإنترنت مرة واحدة لتحميل نماذج المسح المحلية على الجهاز إن لم تكن موجودة مسبقاً. أما **OCR العربي (Tesseract)** فيعمل 100% بدون إنترنت من النموذج المدمج داخل التطبيق.
- **إذن التخزين (أندرويد 7–9 فقط):** يُطلب وقت التشغيل فقط عندما تختار حفظ ملفاتك في المعرض العام أو التنزيلات، ولا يُطلب أبداً لمجرد المشاركة.
