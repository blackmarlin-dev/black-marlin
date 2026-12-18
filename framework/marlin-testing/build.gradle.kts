description = "Testing helpers: start an app on a random port and call it, @MarlinTest, provider overrides."

dependencies {
    api(project(":framework:marlin-core"))
    // @MarlinTest is a JUnit 5 extension; apps bring JUnit themselves.
    compileOnly(platform(libs.junit.bom))
    compileOnly(libs.junit.jupiter)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
