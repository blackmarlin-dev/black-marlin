description = "Email: messages rendered from templates, sent over SMTP now or through marlin-queue with retries; captured in dev and tests."

dependencies {
    api(project(":framework:marlin-core"))
    // SMTP and MIME.
    implementation(libs.angus.mail)
    // Mailer.queue(...) sends through marlin-queue; apps that queue mail already have it.
    compileOnly(project(":framework:marlin-queue"))

    testImplementation(project(":framework:marlin-queue"))
    testImplementation(project(":framework:marlin-server-jdk"))
    // Mailpit, a real SMTP server, in Docker.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
