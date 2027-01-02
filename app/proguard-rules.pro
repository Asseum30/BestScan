# BestScan models
-keep class com.bestscan.app.model.** { *; }

# Tesseract4Android & Leptonica JNI native bindings (must not be renamed/stripped by R8)
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }

# PdfBox-Android resource loading & optional desktop/BouncyCastle classes
-keep class com.tom_roush.pdfbox.pdmodel.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.imageio.**
-dontwarn java.awt.**
-dontwarn java.beans.**
-dontwarn org.apache.commons.logging.**
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder
