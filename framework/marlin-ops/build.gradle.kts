description = "The ops view for production: metrics in Prometheus format, a page of what one instance is doing, and profiles."

dependencies {
    api(project(":framework:marlin-core"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-security"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
