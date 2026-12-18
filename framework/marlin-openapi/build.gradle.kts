description = "OpenAPI spec at /openapi.json and bundled Swagger UI at /docs."

dependencies {
    api(project(":framework:marlin-core"))
}

dependencies {
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
