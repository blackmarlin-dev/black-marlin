description = "WebSockets: @Socket classes with message methods, served by the Helidon engine, with access checks at the upgrade, origin checks, tickets for browsers, limits and rooms."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-server-helidon"))
    implementation(libs.helidon.webserver.websocket)

    // An app with @Socket classes, wired by the processor and started by the testing kit.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(project(":framework:marlin-logging"))
}
