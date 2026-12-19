import java.util.Properties

plugins {
    id("com.android.application")
}

// The release signing key stays on this machine: both settings are in
// local.properties, which is not committed.
val local = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "dev.quemachine.unifiedmessenger"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.quemachine.unifiedmessenger"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Every test starts from a fresh install's look settings and system scales; what it found dirty is logged.
        testInstrumentationRunnerArguments["listener"] = "dev.quemachine.unifiedmessenger.CleanSlate"
        // The owner's own Telegram API id and hash (local.properties, never committed). Without
        // them the app builds and Telegram is not offered.
        buildConfigField("int", "TELEGRAM_API_ID", (local.getProperty("telegramApiId")?.trim()?.toIntOrNull() ?: 0).toString())
        buildConfigField("String", "TELEGRAM_API_HASH", "\"" + (local.getProperty("telegramApiHash")?.trim() ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    signingConfigs {
        local.getProperty("releaseStoreFile")?.let { path ->
            create("release") {
                storeFile = rootProject.file(path)
                storePassword = local.getProperty("releaseStorePassword")
                keyAlias = "release"
                keyPassword = local.getProperty("releaseStorePassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures { buildConfig = true }

    // Built by scripts/build-tdlib.sh (git-ignored). The app builds without it.
    sourceSets.getByName("main") {
        if (file("tdlib/libs").exists()) jniLibs.srcDir("tdlib/libs")
        if (file("tdlib/java").exists()) java.srcDir("tdlib/java")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Built by engine/build-aar.sh.
    implementation(files("libs/engine.aar"))
    implementation("androidx.webkit:webkit:1.18.0")
    // FileProvider, to hand a file to another app under its label.
    implementation("androidx.core:core:1.16.0")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}
