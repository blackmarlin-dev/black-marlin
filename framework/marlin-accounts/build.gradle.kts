description = "User accounts: Argon2id passwords, sign-in, rotating refresh tokens, issued API keys; in memory or on Db."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-security"))
    api(project(":framework:marlin-data"))
    // One-time codes, for codes sent by email and SMS (ADR 0072).
    api(project(":framework:marlin-otp"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}

dependencies {
    // The HTTP tests compile a small app with the real processor, on an in-memory database.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
}
