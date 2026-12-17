rootProject.name = "{{name}}"

plugins {
    // Downloads a Java 25 toolchain when none is installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
