// Spring Cloud Gateway in both its servers, configured the way its reference guide shows: one
// route to the upstream, nothing else.
plugins {
    java
    id("org.springframework.boot") version "4.2.1" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
}

subprojects {
    apply(plugin = "java")
    apply(plugin = "org.springframework.boot")
    apply(plugin = "io.spring.dependency-management")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    repositories {
        mavenCentral()
    }

    extensions.configure<io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension> {
        imports {
            mavenBom("org.springframework.cloud:spring-cloud-dependencies:2026.0.1")
        }
    }

    tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
        archiveFileName.set("app.jar")
    }
}

project(":webflux") {
    dependencies {
        "implementation"("org.springframework.cloud:spring-cloud-starter-gateway-server-webflux")
    }
}

project(":webmvc") {
    dependencies {
        "implementation"("org.springframework.cloud:spring-cloud-starter-gateway-server-webmvc")
    }
}
