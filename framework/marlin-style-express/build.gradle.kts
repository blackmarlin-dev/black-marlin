description = "Express-style routing (planned after the NestJS style). Placeholder module."

dependencies {
    api(project(":framework:marlin-core"))
}

// Only package-info.java exists so far, and javadoc fails with "No public or protected classes
// found to document". Skip it; javadocJar still publishes an (empty) jar, which Maven Central
// accepts. Remove this block when the first public type lands.
tasks.named<Javadoc>("javadoc") {
    enabled = false
}
