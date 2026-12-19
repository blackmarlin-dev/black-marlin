description = "@Cached and @CacheEvict: method results cached in memory or Redis from generated code, evicted on every instance."

dependencies {
    api(project(":framework:marlin-core"))
    // The shared store; apps that set marlin.cache.store: redis already have marlin-redis.
    compileOnly(project(":framework:marlin-redis"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-redis"))
    // Redis in Docker for RedisCacheStore, the way marlin-redis tests it.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}
