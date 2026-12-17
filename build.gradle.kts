// Black Marlin root build.
// Every framework module is a Java 25 library; examples are applications.

plugins {
    base
}

allprojects {
    group = "dev.blackmarlin"
    version = "0.1.0-SNAPSHOT"
}

val javaVersion = 25

subprojects {
    val isFrameworkLibrary = path.startsWith(":framework:") && name != "marlin-bom"
    // Example and benchmark apps are both runnable applications.
    val isExample = path.startsWith(":examples:") || (path.startsWith(":benchmarks:") && path.count { it == ':' } > 1)
    val isTestSuite = path.startsWith(":tests:") && path.count { it == ':' } > 1

    if (isFrameworkLibrary) {
        apply(plugin = "java-library")
        apply(plugin = "maven-publish")
    }
    if (isExample) {
        apply(plugin = "application")
    }
    if (isTestSuite) {
        apply(plugin = "java")
    }

    if (isFrameworkLibrary || isExample || isTestSuite) {
        extensions.configure<JavaPluginExtension> {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of(javaVersion))
            }
        }

        tasks.withType<JavaCompile>().configureEach {
            options.release.set(javaVersion)
            options.encoding = "UTF-8"
            // -parameters keeps parameter names for error messages; -Werror is left off during 0.x.
            options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all,-processing,-serial"))
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }
    }

    if (isFrameworkLibrary) {
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
            withJavadocJar()
        }
        tasks.withType<Javadoc>().configureEach {
            (options as StandardJavadocDocletOptions).apply {
                encoding = "UTF-8"
                // Keep doclint's real checks (broken HTML, bad references) but drop "missing
                // comment/@param/@return" during 0.x; turn "-missing" off before 1.0.
                addStringOption("Xdoclint:all,-missing", "-quiet")
            }
        }
        extensions.configure<PublishingExtension> {
            publications {
                create<MavenPublication>("maven") {
                    from(components["java"])
                    pom {
                        name.set(project.name)
                        description.set("Black Marlin framework module ${project.name}")
                        url.set("https://github.com/black-marlin/black-marlin")
                        licenses {
                            license {
                                name.set("Apache License 2.0")
                                url.set("https://www.apache.org/licenses/LICENSE-2.0")
                            }
                        }
                    }
                }
            }
        }
    }
}
