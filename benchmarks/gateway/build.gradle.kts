description = "Benchmark app: a Marlin gateway in front of the engines benchmark app. Run it with benchmarks/gateway/run.sh."

application {
    mainClass.set("dev.blackmarlin.bench.gateway.Main")
    applicationDefaultJvmArgs = listOf("-XX:+UseCompactObjectHeaders")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    implementation(project(":framework:marlin-server-helidon"))
    implementation(project(":framework:marlin-gateway"))
    implementation(project(":framework:marlin-logging"))
    annotationProcessor(project(":framework:marlin-processor"))
}
