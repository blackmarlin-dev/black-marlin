description = "MongoDB documents and repositories generated at compile time."

dependencies {
    api(project(":framework:marlin-core"))
    api(libs.mongodb.sync)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
