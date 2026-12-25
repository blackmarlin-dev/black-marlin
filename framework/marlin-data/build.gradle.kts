description = "JDBC access: Db builder, connection pool, transactions."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-annotations"))
    // Encryptor, for @Encrypt columns.
    api(project(":framework:marlin-security"))
    // PGobject, to send JSON and nulls with their Postgres types. Apps on Postgres have the driver;
    // Db uses it only for jdbc:postgresql: URLs.
    compileOnly(libs.postgresql)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // An in-memory database for transaction tests.
    testRuntimeOnly(libs.h2)
}
