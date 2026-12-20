plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing: CI can override with DSH_KEYSTORE_FILE / DSH_KEYSTORE_PASSWORD / DSH_KEY_ALIAS / DSH_KEY_PASSWORD
// (e.g. from repository secrets). Without them the committed sideload.keystore is used, so every build
// is signed with the same key and a new APK installs over the old one without losing app data.
val keystoreFile = System.getenv("DSH_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
    ?: rootProject.file("sideload.keystore").path
val keystorePassword = System.getenv("DSH_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
val keyAliasName = System.getenv("DSH_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "dsh"
val keyPasswordValue = System.getenv("DSH_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"

android {
    namespace = "com.mainnetwallet.dsh"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mainnetwallet.dsh"
        minSdk = 24
        // targetSdk 28 is deliberate: apps targeting 29+ may not execute files from their own data
        // directory, which the embedded Linux userland (proot) depends on. This is the same choice Termux makes.
        targetSdk = 28
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "0.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("sideload") {
            storeFile = file(keystoreFile)
            storePassword = keystorePassword
            keyAlias = keyAliasName
            keyPassword = keyPasswordValue
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sideload")
        }
    }

    packaging {
        jniLibs {
            // proot and its loader are executed straight from the native library directory.
            useLegacyPackaging = true
        }
    }

    androidResources {
        // The Linux runtime is already compressed; do not compress it a second time.
        noCompress += listOf("zip", "jsonl", "version")
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
