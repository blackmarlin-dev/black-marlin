description = "One-time codes: issued, verified once and stored as salted hashes, in memory or the database (ADR 0026, 0072)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-data"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
