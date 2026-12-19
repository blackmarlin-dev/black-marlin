description = "Consul for Black Marlin: the app registers itself, and clients find services by name."

dependencies {
    api(project(":framework:marlin-core"))
    // ConsulResolver serves clients; apps that call services by name already have marlin-client.
    compileOnly(project(":framework:marlin-client"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-client"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-testing"))
    // Consul in Docker for the tests, found the way marlin-testcontainers finds Docker.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
