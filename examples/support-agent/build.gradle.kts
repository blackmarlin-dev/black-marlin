description = "Example: an AI support agent with tools, an HTTP endpoint and an MCP server."

application {
    mainClass.set("com.example.support.Main")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    implementation(project(":framework:marlin-server-jdk"))
    implementation(project(":framework:marlin-ai"))
    implementation(project(":framework:marlin-security"))
    implementation(project(":framework:marlin-openapi"))
    implementation(project(":framework:marlin-logging"))
    runtimeOnly(project(":framework:marlin-dev"))
    annotationProcessor(project(":framework:marlin-processor"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.named<JavaExec>("run") {
    workingDir = projectDir
}
