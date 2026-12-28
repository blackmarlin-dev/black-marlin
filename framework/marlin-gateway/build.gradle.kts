description = "Gateway: routes in config sent to the services behind them, with access checks and streaming (ADR 0066)."

dependencies {
    api(project(":framework:marlin-core"))
    implementation(project(":framework:marlin-client"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-annotations"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
