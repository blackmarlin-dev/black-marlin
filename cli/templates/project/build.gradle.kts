// Edited by `marlin add` / `marlin remove` between the marlin markers; everything else is yours.

plugins {
    application
    jacoco
    // marlin:plugins-end
}

group = "{{basePkg}}"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
{{mavenLocal}}    mavenCentral()
}

val marlinVersion = "{{marlinVersion}}"

dependencies {
    implementation(platform("dev.blackmarlin:marlin-bom:$marlinVersion"))
    implementation("dev.blackmarlin:marlin-style-modules")
    // HTTP engine: helidon (production default) or jdk (no dependencies). See docs: servers.
    implementation("dev.blackmarlin:marlin-server-{{server}}")
    // Console logs; write your own with SLF4J: LoggerFactory.getLogger(MyService.class)
    implementation("dev.blackmarlin:marlin-logging")
    annotationProcessor("dev.blackmarlin:marlin-processor:$marlinVersion")

    testImplementation("dev.blackmarlin:marlin-testing")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // marlin:dependencies-end
}

application {
    mainClass = "{{basePkg}}.Main"
    // Compact object headers (Java 25) cut heap use; every app starts with them.
    applicationDefaultJvmArgs = listOf("-XX:+UseCompactObjectHeaders")
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 25
    options.compilerArgs.add("-parameters")
}

// Black Marlin's query checks (a javac plugin in marlin-processor): a mistake in a query, such as
// a relation's column used without its join, fails the build instead of the request.
tasks.named<JavaCompile>("compileJava") {
    options.compilerArgs.add("-Xplugin:Marlin")
}

tasks.test {
    useJUnitPlatform()
}

tasks.named<JavaExec>("run") {
    workingDir = projectDir
}
