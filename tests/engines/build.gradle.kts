description = "Contract tests: every HTTP engine runs the same suite, plus startup wiring that needs a server. Not published."

dependencies {
    testImplementation(project(":framework:marlin-core"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-server-helidon"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
