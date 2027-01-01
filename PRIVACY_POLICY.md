# Privacy Policy — BestScan

**Last updated:** 2027-01-01

## 1. Summary
BestScan is designed for local, private document scanning. **We do not operate servers, do not collect accounts or analytics, do not display ads, and never upload your scanned documents, photos, OCR text, or PINs.**

## 2. Data Stored Locally on Your Device
- **Scanned Documents & Thumbnails:** Stored inside BestScan's private app storage (`files/documents/`). When a document is locked with a PIN, both the PDF and its thumbnail are encrypted locally using an Android Keystore AES-256-GCM key.
- **Document PINs:** Stored only as a salted `PBKDF2-HMAC-SHA256` hash. We cannot view or recover forgotten PINs.
- **Temporary Cache Files:** Decrypted viewer files (`cache/decrypted_tmp/`) and exported share files (`cache/share_tmp/`) are automatically deleted when closed or on startup.
- **Backups Disabled:** `android:allowBackup="false"` and Android 12+ `data_extraction_rules` exclude BestScan files and preferences from cloud backup and device transfer.

## 3. Permissions & Third-Party Libraries
- **Camera / Document Scanner & QR Scanner (Google Play Services ML Kit):** Scanning and QR reading invoke Google Play Services on-device modules. Google Play Services libraries merge `INTERNET` and `ACCESS_NETWORK_STATE` permissions solely so Play Services can download the on-device ML scanner/barcode modules once if missing on your device. Google's handling of Play Services module downloads is governed by Google's Privacy Policy.
- **Arabic OCR (Tesseract4Android):** Runs 100% offline using the bundled `ara.traineddata` model inside the app.
- **Storage (`WRITE_EXTERNAL_STORAGE`, Android 7–9 only):** Requested only when you explicitly choose to save exported images or PDFs to your device's Gallery or Downloads folder on Android 7–9 (`maxSdkVersion="28"`).

## 4. Sharing & Exports
Documents leave BestScan **only** when you explicitly choose to Share, Print, or Save to Gallery/Downloads.

---

# سياسة الخصوصية — BestScan

**تاريخ التحديث:** 2027-01-01

- **لا توجد خوادم أو تتبع أو إعلانات:** لا يجمع BestScan أي بيانات شخصية ولا يرفع مستنداتك أو صورك أو نصوص OCR أو رموز PIN لأي خادم خارجي.
- **التخزين المحلي والتشفير:** تُحفظ جميع المستندات محلياً داخل الذاكرة الخاصة للتطبيق، وتُشفَّر المستندات المقفولة ومصغراتها بمفتاح **Android Keystore (AES-256-GCM)**، ويُحفظ رمز الـ PIN مشفراً بـ `PBKDF2-HMAC-SHA256` فقط (لا يمكن استرجاع رمز PIN المنسي). كما تم تعطيل النسخ الاحتياطي السحابي التلقائي (`allowBackup="false"`).
- **خدمات Google Play:** يعتمد الماسح الضوئي وماسح QR على وحدات **Google Play Services ML Kit** التي قد تستخدم إذن الإنترنت مرة واحدة لتحميل نماذج المسح المحلية على الجهاز إن لم تكن موجودة مسبقاً. أما **OCR العربي (Tesseract)** فيعمل 100% بدون إنترنت من النموذج المدمج داخل التطبيق.
- **إذن التخزين (أندرويد 7–9 فقط):** يُطلب وقت التشغيل فقط عندما تختار حفظ ملفاتك في المعرض أو التنزيلات.
