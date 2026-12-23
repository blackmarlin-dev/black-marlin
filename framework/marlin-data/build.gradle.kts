description = "JDBC access: Db builder, connection pool, transactions."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-annotations"))
    // Encryptor, for @Encrypt columns.
    api(project(":framework:marlin-security"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // An in-memory database for transaction tests.
    testRuntimeOnly(libs.h2)
}
