plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.droidtools.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.droidtools.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 30
        versionName = "0.5.8"
    }

    signingConfigs {
        create("release") {
            val storePath = System.getenv("DROIDTOOLS_KEYSTORE_FILE")
                ?: error("DROIDTOOLS_KEYSTORE_FILE is not configured")
            storeFile = file(storePath)
            storePassword = System.getenv("DROIDTOOLS_STORE_PASSWORD")
                ?: error("DROIDTOOLS_STORE_PASSWORD is not configured")
            keyAlias = System.getenv("DROIDTOOLS_KEY_ALIAS") ?: "droidtools"
            keyPassword = System.getenv("DROIDTOOLS_KEY_PASSWORD")
                ?: error("DROIDTOOLS_KEY_PASSWORD is not configured")
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}
