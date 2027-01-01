# 更曆瘦身混淆保留規則：JSON 為手寫 JsonObject 解析，無反射 POJO 序列化
-keep class com.google.gson.** { *; }
-keep class androidx.security.crypto.** { *; }
# Manifest 引用的組件（widget/receiver/activity）R8 本會保留，顯式兜底
-keep class work.macau.shift.MainActivity { *; }
-keep class * extends android.appwidget.AppWidgetProvider { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
-dontwarn androidx.security.crypto.**

# ---- ML Kit 本地 OCR（debug/release 都開 R8，本地識別全失敗排查後硬化）----
# 已證實：APK 含 libmlkit_google_ocr_pipeline.so 與 assets/mlkit-google-ocr-models
# 中文模型，TextRecognition/ChineseTextRecognizerOptions 類名未混淆。
# 但 ML Kit 還靠 manifest meta-data + 反射實例化 ComponentRegistrar
# （如 com.google.mlkit.vision.text.internal.TextRegistrar）註冊組件，
# 且管線在 com.google.android.gms.internal.mlkit_* 包，不在 com.google.mlkit 下；
# 舊版 firebase-components 的 consumer 規則只 keep 類、不 keep 無參構造函數，
# R8 可能刪構造函數導致 getClient() 初始化失敗。故顯式全保留：
-keep class com.google.mlkit.** { *; }
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
-keep class com.google.firebase.components.** { *; }
-keep class com.google.android.gms.internal.** { *; }
-keep class com.google.android.datatransport.** { *; }
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.internal.**
-dontwarn com.google.firebase.components.**
