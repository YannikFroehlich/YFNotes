import java.util.Properties

// AGP 9 compiles Kotlin itself (built-in Kotlin), no kotlin-android plugin needed.
plugins {
    id("com.android.application") version "9.2.1"
}

// VersionCode = number of commits (monotonic for Android / YFAppstore updates).
// VersionName = Semantic Version from the latest v* git tag (e.g. v1.12.0 -> "1.12.0"; untagged commits get "-dev.N").
val commits = runCatching {
    providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(1)
val semver = runCatching {
    val desc = providers.exec { commandLine("git", "describe", "--tags", "--match", "v*", "--long") }
        .standardOutput.asText.get().trim()
    val m = Regex("""^v(\d+)\.(\d+)(?:\.(\d+))?-(\d+)-""").find(desc)
    if (m != null) {
        val base = "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3].ifEmpty { "0" }}"
        val ahead = m.groupValues[4].toInt()
        if (ahead == 0) base else "$base-dev.$ahead"
    } else "1.0.$commits"
}.getOrDefault("1.0.$commits")

android {
    namespace = "de.yfserver.notes"
    compileSdk = 36
    defaultConfig {
        applicationId = "de.yfserver.notes"
        minSdk = 30
        targetSdk = 36
        versionCode = commits
        versionName = semver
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
