plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStoreFile = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
val releaseStorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull

val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "ai.gamepilot.companion"
    compileSdk = 35

    // Build only the 64-bit ARM APK used by current Android phones such as OnePlus Nord CE 3 Lite.
    // This excludes unused x86 and 32-bit native libraries from the downloadable APK.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    defaultConfig {
        applicationId = "ai.gamepilot.companion"
        minSdk = 26
        targetSdk = 35
        versionCode = (project.findProperty("GAMEPILOT_VERSION_CODE") as String?)?.toIntOrNull() ?: 1
        versionName = "0.1.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    // Release lint currently crashes inside the AndroidX Lifecycle UAST detector
    // with Kotlin 2.3.x. Unit tests and Kotlin compilation remain enabled.
    lint {
        checkReleaseBuilds = false
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Kotlin 2.3+ requires the compilerOptions DSL; kotlinOptions is no longer accepted.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // OpenCV provides local computer-vision primitives for borderless puzzle-board geometry.
    implementation("org.opencv:opencv:4.10.0")
    // LiteRT runtime for the isolated on-device letter-detection experiment.
    implementation("com.google.ai.edge.litert:litert:2.5.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
}
