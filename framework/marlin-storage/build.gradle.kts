description = "File storage: one Storage API over local disk, S3-compatible services and memory, with presigned URLs."

dependencies {
    api(project(":framework:marlin-core"))
    // SigV4.interceptor() signs marlin-client calls; apps that use it already have marlin-client.
    compileOnly(project(":framework:marlin-client"))

    testImplementation(project(":framework:marlin-client"))
    testImplementation(project(":framework:marlin-server-jdk"))
    // an S3 server (RustFS) in Docker for the S3 tests.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
