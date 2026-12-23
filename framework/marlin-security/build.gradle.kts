description = "Security: JWT, sessions, API keys, Argon2id password hashes and AES-256-GCM encryption."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-annotations"))
    // Argon2id for PasswordHasher; the JDK has no Argon2.
    implementation(libs.bcprov)
}

dependencies {
    // The tests compile a small app with the real processor and run it on the JDK engine.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
