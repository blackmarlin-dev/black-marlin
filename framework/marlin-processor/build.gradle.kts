description = "Compile-time annotation processor: generates readable wiring and marlin-metadata.json."

// The processor reads annotations by name, so it has no compile dependency on them.
// Tests compile small apps with it, so they need the annotations and runtime on the classpath.
dependencies {
    // Only to parse MongoDB @Query and @Aggregate templates at build time: the BSON library, not the driver.
    implementation(libs.mongodb.bson)
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-mongo"))
    testImplementation(project(":framework:marlin-client"))
    testImplementation(project(":framework:marlin-scheduler"))
    testImplementation(project(":framework:marlin-queue"))
    testImplementation(project(":framework:marlin-events"))
    testImplementation(project(":framework:marlin-locks"))
    testImplementation(project(":framework:marlin-cache"))
    testImplementation(project(":framework:marlin-kafka"))
    testImplementation(project(":framework:marlin-notifications"))
    testImplementation(project(":framework:marlin-grpc"))
    testImplementation(project(":framework:marlin-sockets"))
    testImplementation(project(":framework:marlin-webhooks"))
    testImplementation(project(":framework:marlin-flags"))
    testImplementation(project(":framework:marlin-money"))
    testImplementation(project(":framework:marlin-admin"))
    // Runs compiled test apps over HTTP, such as @Form uploads.
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
