description = "The networks callers come from: IP database files, the Tor exit list and sightings per account (ADR 0059)."

dependencies {
    api(project(":framework:marlin-core"))
    // DatabaseSightingStore, for apps with a relational database.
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
