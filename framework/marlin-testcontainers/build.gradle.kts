description = "Test resources in containers: MongoDB, Postgres, Redis, Kafka and an S3 server per test run, wired into TestApp's config."

dependencies {
    api(project(":framework:marlin-testing"))
    api(libs.testcontainers.postgresql)
    api(libs.testcontainers.kafka)
    api(libs.testcontainers.mongodb)
    // S3TestResource creates buckets with SigV4; it only runs in apps that have marlin-storage.
    compileOnly(project(":framework:marlin-aws"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
    // Testcontainers logs through SLF4J; this shows its output in test reports.
    testRuntimeOnly(project(":framework:marlin-logging"))
}
