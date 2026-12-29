description = "Firebase without the Admin SDK: ID tokens and session cookies as sign-in, and App Check on routes (ADR 0063)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-security"))
    // Linking Firebase users to accounts, when the app has marlin-accounts and marlin-oauth2's identities.
    compileOnly(project(":framework:marlin-accounts"))
    compileOnly(project(":framework:marlin-oauth2"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-accounts"))
    testImplementation(project(":framework:marlin-oauth2"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
