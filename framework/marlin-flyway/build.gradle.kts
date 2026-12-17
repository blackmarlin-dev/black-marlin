description = "Database migrations with Flyway, run before the server accepts requests."

dependencies {
    api(project(":framework:marlin-core"))
    // Flyway 10+ ships database support in modules: apps add flyway-database-postgresql and the like.
    api(libs.flyway.core)

    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // H2 support is built into flyway-core, so the tests need no database server.
    testRuntimeOnly(libs.h2)
}
