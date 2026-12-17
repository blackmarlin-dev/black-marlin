description = "JDBC access: Db builder, connection pool, transactions."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-annotations"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // An in-memory database for transaction tests.
    testRuntimeOnly(libs.h2)
}
