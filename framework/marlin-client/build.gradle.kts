description = "HTTP client: a fluent Http client and generated @HttpClient interfaces, on java.net.http."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-annotations"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-dev"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
