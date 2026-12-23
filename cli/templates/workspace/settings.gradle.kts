rootProject.name = "{{name}}"

pluginManagement {
    // marlin.app and marlin.library: the build settings every app and library here shares.
    includeBuild("build-logic")
}

plugins {
    // Downloads a Java 25 toolchain when none is installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
{{mavenLocal}}        mavenCentral()
    }
}

// Every folder in apps/ and libs/ with a build.gradle.kts is a project here. `marlin g app` and
// `marlin g library` add them; an app uses a library with implementation(project(":libs:<name>")).
for (group in listOf("apps", "libs")) {
    file(group).listFiles()
        ?.filter { File(it, "build.gradle.kts").isFile }
        ?.sortedBy { it.name }
        ?.forEach { include(":$group:${it.name}") }
}
