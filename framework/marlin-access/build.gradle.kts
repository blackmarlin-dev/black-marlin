description = "Roles, permissions and stored groups in the database: DatabaseAccessSource and AccessAdmin on Db."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-data"))
}

dependencies {
    // The tests compile a small app with the real processor, on an in-memory database.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}
