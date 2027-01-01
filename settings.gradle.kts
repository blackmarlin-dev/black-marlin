rootProject.name = "black-marlin"

plugins {
    // Lets Gradle download a Java 25 toolchain when none is installed, instead of failing with
    // "Cannot find a Java installation ... matching {languageVersion=25}".
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include(
    // Framework modules, published as dev.blackmarlin:<name>
    "framework:marlin-bom",
    "framework:marlin-annotations",
    "framework:marlin-core",
    "framework:marlin-logging",
    "framework:marlin-processor",
    "framework:marlin-style-modules",
    "framework:marlin-style-express",
    "framework:marlin-server-jdk",
    "framework:marlin-server-helidon",
    "framework:marlin-native",
    "framework:marlin-data",
    "framework:marlin-mongo",
    "framework:marlin-flyway",
    "framework:marlin-security",
    "framework:marlin-access",
    "framework:marlin-admin",
    "framework:marlin-accounts",
    "framework:marlin-devices",
    "framework:marlin-otp",
    "framework:marlin-network",
    "framework:marlin-webhooks",
    "framework:marlin-flags",
    "framework:marlin-audit",
    "framework:marlin-gateway",
    "framework:marlin-money",
    "framework:marlin-oauth2",
    "framework:marlin-redis",
    "framework:marlin-cache",
    "framework:marlin-ops",
    "framework:marlin-client",
    "framework:marlin-consul",
    "framework:marlin-scheduler",
    "framework:marlin-locks",
    "framework:marlin-queue",
    "framework:marlin-events",
    "framework:marlin-kafka",
    "framework:marlin-grpc",
    "framework:marlin-sockets",
    "framework:marlin-chat",
    "framework:marlin-notifications",
    "framework:marlin-firebase",
    "framework:marlin-aws",
    "framework:marlin-storage",
    "framework:marlin-template",
    "framework:marlin-mail",
    "framework:marlin-secrets",
    "framework:marlin-openapi",
    "framework:marlin-dev",
    "framework:marlin-testing",
    "framework:marlin-testcontainers",
    "framework:marlin-ai",

    // Test suites that run against several modules; not published
    "tests:engines",
    "tests:fuzz",
    "tests:data",
    "tests:mongo",

    // Example applications
    "examples:first-steps",
    "examples:hello-modules",
    "examples:support-agent",

    // Benchmark apps (benchmarks/README.md)
    "benchmarks:engines",
    "benchmarks:data",
    "benchmarks:jmh",
    "benchmarks:gateway",
    "benchmarks:frameworks-marlin",
)

// The Marlin app of the cross-framework benchmark sits beside the other frameworks' apps.
project(":benchmarks:frameworks-marlin").projectDir = file("benchmarks/frameworks/marlin")
