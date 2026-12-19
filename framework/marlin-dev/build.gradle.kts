description = "Dev mode: Dev UI at /_marlin with routes, config and health."

dependencies {
    api(project(":framework:marlin-core"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    // The sections other modules add: logs, caches, and a pool for the overview.
    testImplementation(project(":framework:marlin-logging"))
    testImplementation(project(":framework:marlin-cache"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}
