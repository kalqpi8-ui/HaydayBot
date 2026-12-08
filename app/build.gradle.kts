plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.farmbot.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.farmbot.app"
        minSdk = 26
        targetSdk = 34
        // Version follows the GitHub Actions build number, so the app and the release match.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
        versionCode = 100 + build
        versionName = "0.8 · build $build"
    }

    // Fixed key so every GitHub build installs over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("farmbot-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
