description = "Redis for Black Marlin: a small client, and shared stores for idempotency, sessions and cache invalidation."

dependencies {
    api(project(":framework:marlin-core"))
    api(libs.jedis)
    // RedisSessionStore implements marlin-security's SessionStore; apps that use it already have marlin-security.
    compileOnly(project(":framework:marlin-security"))

    testImplementation(project(":framework:marlin-security"))
    // Redis in Docker for the tests, the way apps get it.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
