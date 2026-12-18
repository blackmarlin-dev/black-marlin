description = "Cross-framework benchmark: the Marlin app. Run it with benchmarks/frameworks/run.sh."

application {
    mainClass.set("dev.blackmarlin.bench.frameworks.Main")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    implementation(project(":framework:marlin-server-helidon"))
    implementation(project(":framework:marlin-data"))
    implementation(project(":framework:marlin-logging"))
    annotationProcessor(project(":framework:marlin-processor"))
    runtimeOnly(libs.postgresql)
}
