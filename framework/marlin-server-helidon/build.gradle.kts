description = "HTTP engine on Helidon WebServer 4 with virtual threads. The production default; marlin-server-jdk stays for tests and tiny services."

dependencies {
    implementation(project(":framework:marlin-core"))
    implementation(libs.helidon.webserver)
}

