description = "Cross-framework benchmark: the Marlin app. Run it with benchmarks/frameworks/run.sh."

plugins {
    // The suite's marlin-native entry: nativeCompile on a GraalVM JDK 25 (ADR 0046, phase 3).
    id("org.graalvm.buildtools.native") version "1.1.21"
}

application {
    mainClass.set("dev.blackmarlin.bench.frameworks.Main")
}

dependencies {
    implementation(project(":framework:marlin-style-modules"))
    implementation(project(":framework:marlin-server-helidon"))
    implementation(project(":framework:marlin-data"))
    implementation(project(":framework:marlin-client"))
    implementation(project(":framework:marlin-logging"))
    annotationProcessor(project(":framework:marlin-processor"))
    runtimeOnly(libs.postgresql)
    nativeImageCompileOnly(project(":framework:marlin-native"))
}
