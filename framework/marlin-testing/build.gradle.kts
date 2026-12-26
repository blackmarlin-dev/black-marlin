description = "Testing helpers: start an app on a random port and call it, @MarlinTest, provider overrides."

dependencies {
    api(project(":framework:marlin-core"))
    // @MarlinTest is a JUnit 5 extension; apps bring JUnit themselves.
    compileOnly(platform(libs.junit.bom))
    compileOnly(libs.junit.jupiter)
    // TestApp.grpc and StubGrpc (ADR 0037); apps with gRPC have these through marlin-grpc.
    compileOnly(libs.grpc.okhttp)
    compileOnly(libs.grpc.stub)
    compileOnly(libs.helidon.webserver.grpc)

    // ConfigureTest wires a small module, as an app would.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(project(":framework:marlin-server-jdk"))
    testRuntimeOnly(libs.junit.platform.launcher)
}
