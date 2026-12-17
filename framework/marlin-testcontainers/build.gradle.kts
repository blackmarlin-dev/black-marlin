description = "Test resources in containers: a Postgres per test run, wired into TestApp's config."

dependencies {
    api(project(":framework:marlin-testing"))
    api(libs.testcontainers.postgresql)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
    // Testcontainers logs through SLF4J; this shows its output in test reports.
    testRuntimeOnly(project(":framework:marlin-logging"))
}
