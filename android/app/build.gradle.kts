plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ourhome.ledger"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ourhome.ledger"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("VERSION_CODE") ?: System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("VERSION_CODE") ?: System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        // 「비서야」 호출어 인식(Vosk)은 64비트 폰용만 넣어서 앱 크기를 줄임
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // CI에 KEYSTORE_BASE64 등 시크릿이 있으면 고정 키로 서명(업데이트 시 재설치 불필요),
    // 없으면 디버그 키로 서명합니다. 서명 키는 공개 저장소에 절대 커밋하지 않습니다.
    val ksFile = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        if (ksFile != null) {
            create("release") {
                storeFile = file(ksFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = if (ksFile != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.core:core:1.13.1")   // FileProvider (카톡으로 사진 보내기)
    // 「비서야」 호출어: 폰 안에서만 듣는 오프라인 음성 인식 (소리는 밖으로 안 나감)
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
