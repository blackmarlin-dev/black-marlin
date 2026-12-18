description = "Templates for server-rendered pages and emails: jte (compiled to Java at build time) or Handlebars."

dependencies {
    api(project(":framework:marlin-core"))
    // The engines; apps add the one they use (marlin add template, or marlin add handlebars).
    compileOnly(libs.jte)
    compileOnly(libs.handlebars)

    testImplementation(libs.jte)
    testImplementation(libs.handlebars)
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
