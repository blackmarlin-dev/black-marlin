description = "Background jobs: @Worker methods registered at build time; queues in memory, Postgres or Redis, with retries, delays and priorities."

dependencies {
    api(project(":framework:marlin-core"))
    // The stores that keep jobs outside the app; apps that use them already have these.
    compileOnly(project(":framework:marlin-redis"))
    compileOnly(project(":framework:marlin-data"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-dev"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-redis"))
    // Postgres and Redis in Docker, for the stores.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
}
