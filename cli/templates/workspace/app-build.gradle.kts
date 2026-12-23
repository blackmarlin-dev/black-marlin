// Edited by `marlin add` / `marlin remove` between the marlin markers; everything else is yours.
// Java, the processor and JUnit come from marlin.app in ../../build-logic, shared with the workspace.

plugins {
    id("marlin.app")
    // marlin:plugins-end
}

group = "{{basePkg}}"
version = "0.1.0"

dependencies {
    implementation("dev.blackmarlin:marlin-style-modules")
    // HTTP engine: helidon (production default) or jdk (no dependencies). See docs: servers.
    implementation("dev.blackmarlin:marlin-server-{{server}}")
    // Console logs; write your own with SLF4J: LoggerFactory.getLogger(MyService.class)
    implementation("dev.blackmarlin:marlin-logging")
    // marlin:dependencies-end
}

application {
    mainClass = "{{basePkg}}.Main"
}
