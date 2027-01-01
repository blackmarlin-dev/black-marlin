description = "Fuzz tests for the parsers Marlin has above the socket (ADR 0044) and the HTTP/1.1 reader of" +
    " answers under marlin-client and marlin-gateway (ADR 0066). Not published." +
    " `./gradlew build` replays the saved inputs; scripts/fuzz.sh fuzzes for real."

dependencies {
    testImplementation(project(":framework:marlin-core"))
    testImplementation(project(":framework:marlin-client"))
    testImplementation(project(":framework:marlin-security"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jazzer.junit)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    // An input that makes a parser allocate without bound fails as an OutOfMemoryError.
    maxHeapSize = "1g"
    // scripts/fuzz.sh sets JAZZER_FUZZ=1 and picks one test with --tests: Jazzer fuzzes one at a time.
    environment("JAZZER_FUZZ", System.getenv("JAZZER_FUZZ") ?: "")
    System.getenv("JAZZER_MAX_DURATION")?.let { environment("JAZZER_MAX_DURATION", it) }
}
