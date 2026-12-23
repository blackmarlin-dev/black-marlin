description = "MongoDB documents and repositories generated at compile time."

dependencies {
    api(project(":framework:marlin-core"))
    api(libs.mongodb.sync)
    // Encryptor, for @Encrypt fields (ADR 0053).
    api(project(":framework:marlin-security"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
