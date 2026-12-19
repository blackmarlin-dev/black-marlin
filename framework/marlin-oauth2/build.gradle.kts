description = "Sign-in with identity providers (Google, Microsoft, GitLab, GitHub, any OIDC issuer) for marlin-accounts apps."

dependencies {
    api(project(":framework:marlin-accounts"))
    api(project(":framework:marlin-security"))
    implementation(project(":framework:marlin-client"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}

dependencies {
    // The HTTP tests compile a small app with the real processor, on an in-memory database.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
}
