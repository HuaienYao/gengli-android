import java.util.Base64
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "work.macau.shift"
    compileSdk = 34
    defaultConfig {
        applicationId = "work.macau.shift"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "0.1.1"
        // 瘦身：只打包 arm64-v8a（ML Kit 多架構模型是 53MB 主因）
        ndk { abiFilters += "arm64-v8a" }
        // 只保留中文/英文資源，去除庫里的其它語言包
        resConfigs("zh", "en")
    }
    // 固定簽名：CI 從 secrets 注入（KEYSTORE_B64 或 KEYSTORE_PATH + 密碼），
    // 避免 Actions 每次 debug 簽名不同導致覆蓋安裝簽名衝突。本地無環境變量時回退 debug 簽名。
    signingConfigs {
        create("fixed") {
            val b64 = System.getenv("KEYSTORE_B64")?.takeIf { it.isNotBlank() }
            val path = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
            val ksFile = when {
                path != null -> file(path)
                b64 != null -> {
                    val f = layout.buildDirectory.file("signing/gengli-release.jks").get().asFile
                    f.parentFile.mkdirs()
                    f.writeBytes(Base64.getMimeDecoder().decode(b64))
                    f
                }
                else -> null
            }
            if (ksFile != null) {
                storeFile = ksFile
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS") ?: "gengli"
                keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }
    val hasFixedSigning = !(System.getenv("KEYSTORE_B64").isNullOrBlank() && System.getenv("KEYSTORE_PATH").isNullOrBlank())
    buildTypes {
        // debug 包同樣混淆+資源壓縮瘦身；有固定簽名時 debug/release 都用它，可直接覆蓋安裝
        debug {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasFixedSigning) signingConfig = signingConfigs.getByName("fixed")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasFixedSigning) signingConfig = signingConfigs.getByName("fixed")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(bom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // 本地離線中文 OCR（bundled 模型，不依賴 Play 服務，圖片不離開手機）
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}
