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

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
