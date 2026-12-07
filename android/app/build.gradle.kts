plugins {
    id("com.android.application")
}

android {
    namespace = "com.clipdownloader.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.clipdownloader.android"
        // shortcut: Android 10+ only, so saving needs no storage permission (MediaStore / folder picker). Add a legacy path to go lower.
        minSdk = 29
        targetSdk = 36
        versionCode = 2010
        versionName = "2.1.0"
    }

    // One small APK per CPU type instead of one big one with every type inside.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    // Release key from the environment (keep it safe: updates must be signed with the same key); debug key otherwise.
    val keystore = System.getenv("CLIP_KEYSTORE")
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("CLIP_KEYSTORE_PASSWORD")
            keyAlias = "clip"
            keyPassword = System.getenv("CLIP_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // yt-dlp's Python and ffmpeg are run as programs from the native library folder, so it must be unpacked on install.
    packaging {
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    testImplementation("junit:junit:4.13.2")
}
