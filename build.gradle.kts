import java.util.Properties

// AGP 9 compiles Kotlin itself (built-in Kotlin), no kotlin-android plugin needed.
plugins {
    id("com.android.application") version "9.2.1"
}

// Version = number of commits (CI checks out the full history), so every build installs over the previous one
// and the app store sees a higher versionCode. Without git (e.g. ZIP download): 1.
val commits = runCatching {
    providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(1)

android {
    namespace = "de.yfserver.notes"
    compileSdk = 36
    defaultConfig {
        applicationId = "de.yfserver.notes"
        minSdk = 30
        targetSdk = 36
        versionCode = commits
        versionName = "1.0.$commits"
    }
    // One key for debug and release builds, so either can be installed over the other without uninstalling
    // (uninstalling deletes the notebooks). Locally keystore.properties (gitignored), in the CI the same key from the
    // ANDROID_KEYSTORE_* secrets (release.yml). Without either, debug uses the default debug key and release is unsigned.
    val keys = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
        Properties().apply { f.inputStream().use { load(it) } }
    } ?: System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }?.let { path ->
        Properties().apply {
            setProperty("storeFile", path)
            setProperty("storePassword", System.getenv("ANDROID_KEYSTORE_PASSWORD"))
            setProperty("keyAlias", System.getenv("ANDROID_KEY_ALIAS"))
            setProperty("keyPassword", System.getenv("ANDROID_KEYSTORE_PASSWORD"))
        }
    }
    signingConfigs {
        if (keys != null) create("yf") {
            storeFile = file(keys.getProperty("storeFile"))
            storePassword = keys.getProperty("storePassword")
            keyAlias = keys.getProperty("keyAlias")
            keyPassword = keys.getProperty("keyPassword")
        }
    }
    buildTypes {
        val yf = signingConfigs.findByName("yf")
        debug { if (yf != null) signingConfig = yf }
        release { signingConfig = yf }
    }
}

dependencies {
    // Front-buffered rendering (LowLatencyCanvasView) for the stroke in progress, as in YFPaint.
    implementation("androidx.graphics:graphics-core:1.0.4")
    // Predicts where the pen goes next, drawn as a short temporary tail to hide the remaining latency.
    implementation("androidx.input:input-motionprediction:1.0.1")
    // FileProvider for sharing exported PDFs/PNGs. graphics-core already ships this version, declared to compile against it.
    implementation("androidx.core:core:1.10.1")
    // On-device handwriting recognition for searching handwritten notes (de-DE model downloaded once on demand).
    implementation("com.google.mlkit:digital-ink-recognition:18.1.0")
}
