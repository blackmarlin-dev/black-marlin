description = "Webhooks: signed deliveries to subscribers' endpoints through the queue, and verified incoming webhooks (ADR 0060)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-queue"))
    // DatabaseWebhookStore, for apps with a relational database.
    compileOnly(project(":framework:marlin-data"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}
