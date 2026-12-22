plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.ysogabe.miharashi.panel"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.ysogabe.miharashi.panel"
        // Echo Show 5 の LineageOS 18.1 は Android 11(API 30)
        minSdk = 30
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "3g"
            if (System.getenv("PANEL_VIDEO_FRAMES") != null) it.outputs.upToDateWhen { false }
            it.environment("TZ", "Asia/Tokyo")
        }
    }
}

dependencies {
    // Muse 直結の例外依存(設計書 §3.5)。版は固定し gradle/verification-metadata.xml で sha256 を検証する。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.80.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    // android.jar の org.json はスタブなので、JVM の単体テストでは本物を使う
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
