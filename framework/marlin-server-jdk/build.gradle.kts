description = "HTTP engine on the JDK HTTP server with virtual threads. Used until the engine spike picks Helidon WebServer or Netty."

dependencies {
    implementation(project(":framework:marlin-core"))
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
