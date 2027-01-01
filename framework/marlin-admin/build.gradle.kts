description = "An admin screen from entities: @Admin classes, list and detail screens and their /admin/api, for marlin add admin (ADR 0098)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-data"))

    // An app with admin classes over a Postgres table, as `marlin add admin` and `marlin g admin` write them.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-annotations"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-helidon"))
    testImplementation(project(":framework:marlin-flyway"))
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
    testRuntimeOnly(libs.flyway.postgresql)
}
