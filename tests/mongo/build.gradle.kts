description = "marlin-mongo on a real MongoDB replica set: generated codecs, repositories, validation and indexes. Needs Docker. Not published."

dependencies {
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-mongo"))
    testImplementation(project(":framework:marlin-money"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
