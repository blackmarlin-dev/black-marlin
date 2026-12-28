description = "In-process events between modules: records sent with AppEvents.emit to @OnEvent methods, now, after the commit, or on a virtual thread."

dependencies {
    api(project(":framework:marlin-core"))

    // An app with @OnEvent methods, wired by the processor and started by the testing kit.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
