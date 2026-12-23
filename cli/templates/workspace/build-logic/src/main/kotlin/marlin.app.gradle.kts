// An app: a Black Marlin service with a Main, run with `marlin dev`.
plugins {
    id("marlin.java")
    application
}

application {
    // Compact object headers (Java 25) cut heap use; every app starts with them.
    applicationDefaultJvmArgs = listOf("-XX:+UseCompactObjectHeaders")
}

tasks.named<JavaExec>("run") {
    workingDir = projectDir
}
