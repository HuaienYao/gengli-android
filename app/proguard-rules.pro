# 更曆瘦身混淆保留規則：JSON 為手寫 JsonObject 解析，無反射 POJO 序列化
-keep class com.google.gson.** { *; }
-keep class com.google.mlkit.** { *; }
-keep class androidx.security.crypto.** { *; }
# Manifest 引用的組件（widget/receiver/activity）R8 本會保留，顯式兜底
-keep class work.macau.shift.MainActivity { *; }
-keep class * extends android.appwidget.AppWidgetProvider { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
-dontwarn com.google.mlkit.**
-dontwarn androidx.security.crypto.**
