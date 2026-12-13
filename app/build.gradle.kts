import java.io.File
import java.util.Base64
import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.alkamel.network"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.mohammedkamel.alkamelnet.portal2026"
        minSdk = 24
        targetSdk = 35
        versionCode = 69
        versionName = "1.8.5"
        System.getenv("ALKAMEL_VERSION_CODE")?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let {
            versionCode = it
        }
        System.getenv("ALKAMEL_VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            versionName = it
        }
    }

    val releaseKeystoreBase64 = (
        System.getenv("KEYSTORE_BASE64")
            ?: System.getenv("ANDROID_KEYSTORE_BASE64")
            ?: (project.findProperty("KEYSTORE_BASE64") as String?)
    )?.trim().orEmpty()
    val releaseKeystorePath = (
        System.getenv("KEYSTORE_PATH")
            ?: System.getenv("KEYSTORE_FILE")
            ?: System.getenv("ANDROID_KEYSTORE_PATH")
            ?: (project.findProperty("KEYSTORE_PATH") as String?)
    )?.trim().orEmpty()
    val releaseStorePassword = (
        System.getenv("STORE_PASSWORD")
            ?: System.getenv("KEYSTORE_PASSWORD")
            ?: System.getenv("ANDROID_STORE_PASSWORD")
            ?: (project.findProperty("STORE_PASSWORD") as String?)
    )?.trim().orEmpty()
    val releaseKeyAlias = (
        System.getenv("KEY_ALIAS")
            ?: System.getenv("ANDROID_KEY_ALIAS")
            ?: (project.findProperty("KEY_ALIAS") as String?)
    )?.trim().orEmpty()
    val releaseKeyPassword = (
        System.getenv("KEY_PASSWORD")
            ?: System.getenv("ANDROID_KEY_PASSWORD")
            ?: (project.findProperty("KEY_PASSWORD") as String?)
    )?.trim().orEmpty()

    val resolvedReleaseKeystoreFile: File? = when {
        releaseKeystorePath.isNotEmpty() -> file(releaseKeystorePath)
        releaseKeystoreBase64.isNotEmpty() -> {
            val decoded = layout.buildDirectory.file("signing/alkamel-release.jks").get().asFile
            decoded.parentFile.mkdirs()
            val cleanB64 = releaseKeystoreBase64.replace("\\s+".toRegex(), "")
            decoded.writeBytes(Base64.getDecoder().decode(cleanB64))
            decoded
        }
        else -> null
    }

    val hasCompleteReleaseSigning =
        resolvedReleaseKeystoreFile != null &&
            resolvedReleaseKeystoreFile.isFile &&
            resolvedReleaseKeystoreFile.length() > 0L &&
            releaseStorePassword.isNotEmpty() &&
            releaseKeyAlias.isNotEmpty() &&
            releaseKeyPassword.isNotEmpty()

    val isReleaseBuildRequested = gradle.startParameter.taskNames.any { task ->
        task.contains("Release", ignoreCase = true)
    }
    if (isReleaseBuildRequested && !hasCompleteReleaseSigning) {
        throw GradleException(
            "Fixed release signing is required for Alkamel-Net distribution builds. " +
                "Provide KEYSTORE_PATH (or KEYSTORE_BASE64), STORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD " +
                "via GitHub Secrets or environment variables. Ephemeral/random keystores are disabled."
        )
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            if (hasCompleteReleaseSigning) {
                storeFile = resolvedReleaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        release {
            if (hasCompleteReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}


dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
}
