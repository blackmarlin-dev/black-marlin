description = "Scheduled jobs: @Cron and @Every methods registered at build time, run once per tick across instances."

dependencies {
    api(project(":framework:marlin-core"))
    // With the app's Locks, a job's run holds a lock, so no instance starts the next while it runs.
    api(project(":framework:marlin-locks"))
    // The locks that make a tick run once across instances; apps that use them already have these.
    compileOnly(project(":framework:marlin-redis"))
    compileOnly(project(":framework:marlin-data"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-dev"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-redis"))
    // Redis in Docker for RedisJobLock, the way marlin-redis tests it.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}
