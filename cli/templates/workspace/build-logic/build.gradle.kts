// The shared build settings, as plugins: marlin.app for apps, marlin.library for libraries.
plugins {
    `kotlin-dsl`
}

// These plugins run inside Gradle, not in the apps, so they target the Java every Gradle 9 runs on.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
