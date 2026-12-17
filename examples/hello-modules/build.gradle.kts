description = "Example: a NestJS-style REST API with a module graph, a guard, profiles and .env."

application {
    mainClass.set("com.example.hello.Main")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    implementation(project(":framework:marlin-server-helidon"))
    implementation(project(":framework:marlin-openapi"))
    implementation(project(":framework:marlin-security"))
    implementation(project(":framework:marlin-logging"))
    runtimeOnly(project(":framework:marlin-dev"))
    annotationProcessor(project(":framework:marlin-processor"))

    testImplementation(project(":framework:marlin-testing"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.named<JavaExec>("run") {
    // .env and ./config are read from the project folder.
    workingDir = projectDir
}
