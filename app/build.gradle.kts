plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val buildNum = (System.getenv("BUILD_NUMBER") ?: "1").toInt()

android {
    namespace = "com.elena.explorer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.elena.explorer"
        minSdk = 26
        targetSdk = 34
        versionCode = buildNum
        versionName = "1.0.$buildNum"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // "full" is the normal build. "legacy" targets Android 10 so that boxes and TVs without an
    // "All files access" screen can allow the ordinary "Files and media" permission instead.
    flavorDimensions += "target"
    productFlavors {
        create("full") {
            dimension = "target"
            buildConfigField("boolean", "LEGACY", "false")
            buildConfigField("boolean", "BOX", "false")
        }
        // "box" is for Android 11+ boxes and TVs: same file access as the phone build (All files access,
        // allowed with ADB when the box has no settings screen for it) but with the TV defaults.
        create("box") {
            dimension = "target"
            buildConfigField("boolean", "LEGACY", "false")
            buildConfigField("boolean", "BOX", "true")
        }
        create("legacy") {
            dimension = "target"
            targetSdk = 29
            buildConfigField("boolean", "LEGACY", "true")
            buildConfigField("boolean", "BOX", "false")
        }
    }

    signingConfigs {
        create("elena") {
            storeFile = rootProject.file("elena.keystore")
            storePassword = "elenakodi"
            keyAlias = "elena"
            keyPassword = "elenakodi"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("elena")
        }
        debug {
            signingConfig = signingConfigs.getByName("elena")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += "-opt-in=androidx.media3.common.util.UnstableApi"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            pickFirsts += listOf("**/libc++_shared.so")
            useLegacyPackaging = true
        }
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.media3:media3-exoplayer:1.9.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.0")
    implementation("androidx.media3:media3-common:1.9.0")
    implementation("androidx.media3:media3-datasource-okhttp:1.9.0")
    // FFmpeg audio decoders (AC3 / E-AC3 / DTS / TrueHD ...), same as ElenaKodi
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.videolan.android:libvlc-all:3.6.5")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // yt-dlp + ffmpeg: video pages (YouTube, Instagram, TikTok and 1000+ other sites) downloaded for paired phones
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    // libtorrent: magnet links downloaded for paired phones (same engine/version as Shadow Kodi)
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-39")
    implementation("org.libtorrent4j:libtorrent4j-android-arm:2.1.0-39")
}
