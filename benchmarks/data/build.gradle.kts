description = "Benchmark: marlin-data repositories against hand-written SQL on Db and Spring Data JPA. Run it with benchmarks/data/run.sh."

application {
    mainClass.set("org.openjdk.jmh.Main")
    applicationDefaultJvmArgs = listOf("-XX:+UseCompactObjectHeaders")
}

dependencies {
    implementation(project(":framework:marlin-data"))
    annotationProcessor(project(":framework:marlin-processor"))
    implementation(libs.jmh.core)
    annotationProcessor(libs.jmh.generator)
    implementation(libs.spring.data.jpa)
    implementation(libs.spring.orm)
    implementation(libs.hibernate.core)
    implementation(libs.hikaricp)
    runtimeOnly(libs.postgresql)
}
