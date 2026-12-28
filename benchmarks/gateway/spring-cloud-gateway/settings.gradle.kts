// A standalone build, not part of the Black Marlin build: benchmarks/gateway/run.sh builds it with
// the repository's Gradle wrapper (./gradlew -p benchmarks/gateway/spring-cloud-gateway bootJar).
rootProject.name = "bench-spring-cloud-gateway"
include("webflux", "webmvc")
