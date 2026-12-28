description = "marlin-data on a real Postgres: generated repositories, paging, locking and tenancy. Needs Docker. Not published."

dependencies {
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-audit"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-dev"))
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
}

tasks.named<Test>("test") {
    // SubdomainTenancyTest sends Host headers, which the JDK's HttpClient sets itself unless allowed.
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "host")
}
