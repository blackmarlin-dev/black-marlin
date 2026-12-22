description = "Kafka: @Event records, Events.publish and @Consumer methods checked at build time, with retries, dead-letter topics and an outbox in Postgres or MongoDB."

dependencies {
    api(project(":framework:marlin-core"))
    api(libs.kafka.clients)
    // DatabaseOutbox, for apps on Postgres; they already have marlin-data.
    compileOnly(project(":framework:marlin-data"))
    // MongoOutbox, for apps on MongoDB; they already have marlin-mongo.
    compileOnly(project(":framework:marlin-mongo"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-mongo"))
    // Kafka and Postgres in Docker.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
    testRuntimeOnly(project(":framework:marlin-logging"))
}
