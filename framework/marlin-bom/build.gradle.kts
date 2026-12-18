description = "Bill of materials: one version for every Black Marlin module."

plugins {
    `java-platform`
    `maven-publish`
}

dependencies {
    constraints {
        rootProject.subprojects
            .filter { it.path.startsWith(":framework:") && it.name !in setOf("marlin-bom", "marlin-style-express") }
            .forEach { api("${it.group}:${it.name}:${it.version}") }
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["javaPlatform"])
        }
    }
}
