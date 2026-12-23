// Edited by `marlin add` / `marlin remove` between the marlin markers; everything else is yours.
// Java, the processor and JUnit come from marlin.library in ../../build-logic.

plugins {
    id("marlin.library")
    // marlin:plugins-end
}

group = "{{basePkg}}"
version = "0.1.0"

dependencies {
    // What apps get with this library: modules and the annotations they use.
    api("dev.blackmarlin:marlin-style-modules")
    // Tests start the library's module on the JDK's built-in server.
    testImplementation("dev.blackmarlin:marlin-server-jdk")
    // marlin:dependencies-end
}
