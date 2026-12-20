plugins {
    // Only for the tests' .proto files; apps get the plugin from `marlin add grpc`.
    alias(libs.plugins.protobuf)
}

description = "gRPC: services from .proto files, with plain blocking methods checked at build time, served by the Helidon engine on the app's port."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-server-helidon"))
    // @GrpcClient channels find services and fetch OAuth2 tokens as HTTP clients do.
    api(project(":framework:marlin-client"))
    api(libs.helidon.webserver.grpc)
    // The client side (GrpcChannel, TestApp.grpc, StubGrpc's callers): grpc-java's OkHttp transport.
    // Helidon's gRPC client drops grpc-message and the error details trailers.
    api(libs.grpc.okhttp)
    api(libs.grpc.api)
    api(libs.grpc.stub)
    api(libs.grpc.protobuf)
    // The standard grpc.health.v1 service and its generated classes.
    implementation(libs.grpc.services)
    api(libs.protobuf.java)
    constraints {
        // grpc-java's Guava 33.3 uses sun.misc.Unsafe, which Java 25 warns about on every run.
        api(libs.guava)
    }

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-security"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(project(":framework:marlin-logging"))
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.asProvider().get()}"
    }
    plugins {
        create("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}"
        }
    }
    generateProtoTasks {
        all().configureEach {
            plugins {
                // javax.annotation.Generated isn't in the JDK since Java 11; leave it out.
                create("grpc") {
                    option("@generated=omit")
                }
            }
        }
    }
}
