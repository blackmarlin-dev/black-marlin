description = "AWS: SigV4 request signing and the standard credentials chain, shared by S3 storage and Secrets Manager."

dependencies {
    api(project(":framework:marlin-core"))
    // SigV4.interceptor() signs marlin-client calls; apps that use it already have marlin-client.
    compileOnly(project(":framework:marlin-client"))

    testImplementation(project(":framework:marlin-client"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
