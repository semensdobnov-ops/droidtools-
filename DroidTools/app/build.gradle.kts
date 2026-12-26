plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val isReleaseBuildRequested = gradle.startParameter.taskNames.any {
    it.contains("assembleRelease", ignoreCase = true) ||
        it.contains("bundleRelease", ignoreCase = true)
}

android {
    namespace = "com.droidtools.app"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.droidtools.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 130
        versionName = "0.11.60"
    }

    signingConfigs {
        if (isReleaseBuildRequested) {
            create("release") {
                val storePath = System.getenv("DROIDTOOLS_KEYSTORE_FILE")
                    ?: error("DROIDTOOLS_KEYSTORE_FILE is not configured for a release build")
                storeFile = file(storePath)
                storePassword = System.getenv("DROIDTOOLS_STORE_PASSWORD")
                    ?: error("DROIDTOOLS_STORE_PASSWORD is not configured for a release build")
                keyAlias = System.getenv("DROIDTOOLS_KEY_ALIAS") ?: "droidtools"
                keyPassword = System.getenv("DROIDTOOLS_KEY_PASSWORD")
                    ?: error("DROIDTOOLS_KEY_PASSWORD is not configured for a release build")
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (isReleaseBuildRequested) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
        }
    }

    packaging {
        jniLibs {
            // The ARM64 Apple signing bridge is launched as a private native executable.
            // Extract JNI libraries into nativeLibraryDir so ProcessBuilder can execute it.
            useLegacyPackaging = true
        }
        resources {
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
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

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
    implementation("com.googlecode.plist:dd-plist:1.30")
    testImplementation("junit:junit:4.13.2")
}
