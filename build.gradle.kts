// Black Marlin root build.
// Every framework module is a Java 25 library; examples are applications.

plugins {
    base
}

// The version lives in gradle.properties; the CLI's Cargo.toml must match it (a CLI test checks).
allprojects {
    group = "dev.blackmarlin"
}

val javaVersion = 25

subprojects {
    val isFrameworkLibrary = path.startsWith(":framework:") && name != "marlin-bom"
    // Example and benchmark apps are both runnable applications.
    val isExample = path.startsWith(":examples:") || (path.startsWith(":benchmarks:") && path.count { it == ':' } > 1)
    val isTestSuite = path.startsWith(":tests:") && path.count { it == ':' } > 1
    // Placeholders stay out of releases until they have code.
    val isPublished = isFrameworkLibrary && name != "marlin-style-express"

    if (isFrameworkLibrary) {
        apply(plugin = "java-library")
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
            // Marlin's query checks (a javac plugin in marlin-processor, ADR 0086), wherever the
            // processor is on the processor path, as generated apps' compileJava runs them.
            val processorPath = options.annotationProcessorPath
            options.compilerArgumentProviders.add(CommandLineArgumentProvider {
                if (processorPath?.files?.any { it.path.contains("marlin-processor") } == true) {
                    listOf("-Xplugin:Marlin")
                } else {
                    emptyList()
                }
            })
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
    }
    if (isPublished) {
        apply(plugin = "maven-publish")
        extensions.configure<PublishingExtension> {
            publications {
                create<MavenPublication>("maven") {
                    from(components["java"])
                }
            }
        }
    }

    // Every published module (the libraries and the BOM) gets the POM Maven Central requires, a
    // staging repository for the release bundle, and signatures when the release key is set.
    if (path.startsWith(":framework:")) {
        pluginManager.withPlugin("maven-publish") {
            apply(plugin = "signing")
            val publishing = extensions.getByType<PublishingExtension>()
            publishing.publications.withType<MavenPublication>().configureEach {
                pom {
                    name.set(project.name)
                    description.set(provider { project.description ?: "Black Marlin framework module ${project.name}" })
                    url.set("https://blackmarlin.dev")
                    inceptionYear.set("2026")
                    licenses {
                        license {
                            name.set("Apache License 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0")
                            distribution.set("repo")
                        }
                    }
                    organization {
                        name.set("SAULTECH SOLUTION NIG LTD")
                        url.set("https://blackmarlin.dev")
                    }
                    developers {
                        developer {
                            id.set("saultech")
                            name.set("Black Marlin maintainers")
                            organization.set("SAULTECH SOLUTION NIG LTD")
                            organizationUrl.set("https://blackmarlin.dev")
                        }
                    }
                    scm {
                        url.set("https://github.com/blackmarlin-dev/black-marlin")
                        connection.set("scm:git:https://github.com/blackmarlin-dev/black-marlin.git")
                        developerConnection.set("scm:git:ssh://git@github.com/blackmarlin-dev/black-marlin.git")
                    }
                    issueManagement {
                        system.set("GitHub")
                        url.set("https://github.com/blackmarlin-dev/black-marlin/issues")
                    }
                }
            }
            // scripts/release/publish-central.sh zips this folder and uploads it to Maven Central.
            publishing.repositories.maven {
                name = "central"
                url = rootProject.layout.buildDirectory.dir("central-staging").get().asFile.toURI()
            }
            // The release workflow sets these from GitHub secrets; local builds skip signing.
            val signingKey = providers.environmentVariable("SIGNING_KEY").orNull?.takeIf { it.isNotBlank() }
            if (signingKey != null) {
                extensions.configure<SigningExtension> {
                    useInMemoryPgpKeys(signingKey, providers.environmentVariable("SIGNING_PASSWORD").orNull)
                    sign(publishing.publications)
                }
            }
        }
    }
}
