description = "Contract tests: every HTTP engine runs the same suite, plus startup wiring that needs a server. Not published."

dependencies {
    testImplementation(project(":framework:marlin-core"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-server-helidon"))
    // Sockets on each engine: served on Helidon, refused at startup on the JDK engine (ADR 0069).
    testImplementation(project(":framework:marlin-sockets"))
    // The allocation test's app has a generated controller (ADR 0046).
    testImplementation(project(":framework:marlin-style-modules"))
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    // The JDK server reads its limits once per JVM, so each suite gets its own (ADR 0044).
    forkEvery = 1
    // The whole message, so a CI log shows what failed: AllocationTest's table of bytes per request.
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    // MARLIN_ALLOCATION_RECORD=1 ./gradlew :tests:engines:test --tests '*AllocationTest' rewrites the baseline.
    environment("MARLIN_ALLOCATION_RECORD", System.getenv("MARLIN_ALLOCATION_RECORD") ?: "")
}
