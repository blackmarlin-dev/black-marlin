description = "Audit logs on data: reads the history the generated repositories write for @Audited tables (ADR 0061)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-data"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
