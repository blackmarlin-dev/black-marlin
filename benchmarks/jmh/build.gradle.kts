description = "Micro-benchmarks of Marlin's hot paths with JMH: the request path in process, routing and JSON. Run them with benchmarks/jmh/run.sh."

application {
    mainClass.set("org.openjdk.jmh.Main")
    applicationDefaultJvmArgs = listOf("-XX:+UseCompactObjectHeaders")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    annotationProcessor(project(":framework:marlin-processor"))
    implementation(libs.jmh.core)
    annotationProcessor(libs.jmh.generator)
    // Compared with Jackson in JsonLibrariesBenchmark; its annotation processor writes the converters.
    implementation(libs.dsl.json)
    annotationProcessor(libs.dsl.json)
}
