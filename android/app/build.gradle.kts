import java.security.MessageDigest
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

val matrixSdkVersion = "2026.12.22"
val matrixSdkSha256 = "8c5edfad7ad42875afb79f9561f0a9a47e90bf05db7afc6a297ccee0055e367a"

// The project verifies no other download, so this one, a prebuilt library that holds keys, is checked by hand.
val matrixSdkFile = configurations.detachedConfiguration(
    dependencies.create("org.matrix.rustcomponents:sdk-android:$matrixSdkVersion@aar"),
)
val verifyMatrixSdk = tasks.register("verifyMatrixSdk") {
    val files: FileCollection = matrixSdkFile
    val expected = matrixSdkSha256
    inputs.files(files)
    doLast {
        val actual = MessageDigest.getInstance("SHA-256").digest(files.singleFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(actual == expected) { "The Matrix SDK that was downloaded is not the pinned one: $actual" }
    }
}
tasks.named("preBuild") { dependsOn(verifyMatrixSdk) }

// Built by scripts/fetch-simplex.sh (git-ignored). The app builds without it.
val simplex = file("simplex/libs/arm64-v8a/libsimplex.so").exists()

// -PsmsRole=true makes a build that can be the phone's SMS app. Without it nothing of that is in the manifest, so
// the phone does not offer Pigeon for it.
val smsRole = providers.gradleProperty("smsRole").orNull == "true"

androidComponents {
    onVariants { variant -> if (smsRole) variant.sources.manifests.addStaticManifestFile("src/sms/AndroidManifest.xml") }
}

android {
    namespace = "dev.polymatheiia.pigeon"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.polymatheiia.pigeon"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        // A build that can be the SMS app says so: without the flag a later build would give the role up.
        versionName = if (smsRole) "0.1-sms" else "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Every test starts from a fresh install's look settings and system scales; what it found dirty is logged.
        testInstrumentationRunnerArguments["listener"] = "dev.polymatheiia.pigeon.CleanSlate"
        // The owner's own Telegram API id and hash (local.properties, never committed). Without
        // them the app builds and Telegram is not offered.
        buildConfigField("int", "TELEGRAM_API_ID", (local.getProperty("telegramApiId")?.trim()?.toIntOrNull() ?: 0).toString())
        buildConfigField("String", "TELEGRAM_API_HASH", "\"" + (local.getProperty("telegramApiHash")?.trim() ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
        buildConfigField("boolean", "SIMPLEX", simplex.toString())
        buildConfigField("boolean", "SMS_ROLE", smsRole.toString())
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
        // -PappIdSuffix=.sxspike builds a debug app that sits beside the installed one, for a try on a real phone.
        debug { providers.gradleProperty("appIdSuffix").orNull?.let { applicationIdSuffix = it } }
        release {
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures { buildConfig = true }

    // The SimpleX core is over 200 MB unpacked: with it the libraries are compressed in the APK and unpacked at install.
    packaging { jniLibs { useLegacyPackaging = simplex } }

    // Built by scripts/build-tdlib.sh (git-ignored). The app builds without it.
    sourceSets.getByName("main") {
        if (file("tdlib/libs").exists()) jniLibs.srcDir("tdlib/libs")
        if (file("tdlib/java").exists()) java.srcDir("tdlib/java")
        if (simplex) jniLibs.srcDir("simplex/libs")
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
    // The QR code of a SimpleX link.
    implementation("com.google.zxing:core:3.5.4")

    // Matrix: the Rust SDK's Kotlin bindings, pinned. [verifyMatrixSdk] checks that what was downloaded is that file.
    implementation("org.matrix.rustcomponents:sdk-android:$matrixSdkVersion")
    // Its calls are suspending ones.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}
