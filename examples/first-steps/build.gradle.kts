description = "Example: the app the First steps tutorial builds, a bookmarks API with accounts, Postgres and a TypeScript client."

application {
    mainClass.set("com.example.shelf.Main")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    implementation(project(":framework:marlin-server-helidon"))
    implementation(project(":framework:marlin-logging"))
    implementation(project(":framework:marlin-openapi"))
    runtimeOnly(project(":framework:marlin-dev"))
    implementation(project(":framework:marlin-data"))
    implementation(project(":framework:marlin-flyway"))
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.flyway.postgresql)
    implementation(project(":framework:marlin-security"))
    implementation(project(":framework:marlin-accounts"))
    annotationProcessor(project(":framework:marlin-processor"))

    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// The build checks @Table records and @Query SQL against db/schema.json; `marlin db sync` updates it.
tasks.named<JavaCompile>("compileJava") {
    val schema = layout.projectDirectory.file("db/schema.json").asFile
    val migrations = layout.projectDirectory.dir("src/main/resources/db/migration").asFile
    options.compilerArgs.addAll(listOf("-Amarlin.schema=$schema", "-Amarlin.migrations=$migrations"))
    inputs.files(schema, fileTree(migrations)).withPropertyName("marlinSchema").optional()
}

tasks.named<JavaExec>("run") {
    // .env is read from the project folder.
    workingDir = projectDir
}
