description = "Benchmark app: the same Marlin app on every HTTP engine. Run it with benchmarks/engines/run.sh."

application {
    mainClass.set("dev.blackmarlin.bench.Main")
    applicationDefaultJvmArgs = listOf("-XX:+UseCompactObjectHeaders")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    // Both engines; run.sh picks one per run with --marlin.server.engine.
    implementation(project(":framework:marlin-server-helidon"))
    implementation(project(":framework:marlin-server-jdk"))
    implementation(project(":framework:marlin-logging"))
    annotationProcessor(project(":framework:marlin-processor"))
}
