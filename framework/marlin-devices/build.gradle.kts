description = "The devices signed in to each account: lists, remote sign-out, new-device emails and trusted devices (ADR 0059)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-accounts"))
    // New-device emails, when the app has marlin-mail.
    compileOnly(project(":framework:marlin-mail"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-mail"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}
