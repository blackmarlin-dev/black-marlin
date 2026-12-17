description = "Readable console logs: SLF4J, System.Logger and java.util.logging in one coloured format."

dependencies {
    api(project(":framework:marlin-core"))
    // The logging API apps write against (ADR 0008). Marlin is the SLF4J provider: no Logback.
    api(libs.slf4j.api)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
