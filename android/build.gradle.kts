// The Matrix SDK is compiled with a newer Kotlin than the one the Android plugin brings, which cannot read it.
buildscript {
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0") }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
}
