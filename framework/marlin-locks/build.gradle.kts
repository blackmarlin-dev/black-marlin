description = "Locks for app code: leases with fencing tokens on Postgres, MongoDB, Redis or memory."

dependencies {
    api(project(":framework:marlin-core"))
    // The stores, for apps that already have one of these.
    compileOnly(project(":framework:marlin-data"))
    compileOnly(project(":framework:marlin-mongo"))
    compileOnly(project(":framework:marlin-redis"))

    // An app with @Leader methods, wired by the processor and started by the testing kit.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-mongo"))
    testImplementation(project(":framework:marlin-redis"))
    // Postgres, MongoDB and Redis in Docker, for each store.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
}
