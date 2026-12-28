// Java 25, the Black Marlin processor and JUnit, for every app and library in the workspace.
plugins {
    java
    jacoco
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val marlinVersion = catalog.findVersion("marlin").get().requiredVersion
val junitVersion = catalog.findVersion("junit").get().requiredVersion

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

dependencies {
    "implementation"(platform("dev.blackmarlin:marlin-bom:$marlinVersion"))
    "annotationProcessor"("dev.blackmarlin:marlin-processor:$marlinVersion")
    "testImplementation"("dev.blackmarlin:marlin-testing")
    "testImplementation"(platform("org.junit:junit-bom:$junitVersion"))
    "testImplementation"("org.junit.jupiter:junit-jupiter")
    "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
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

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
