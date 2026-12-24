description = "Feature flags: on or off per tenant, role, account or a stable percentage, decided once per request (ADR 0060)."

dependencies {
    api(project(":framework:marlin-core"))
    // DatabaseFlagStore, for flags that change at runtime.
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
