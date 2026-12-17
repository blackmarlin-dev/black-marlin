description = "Black Marlin core runtime: app builder, router, container, config, JSON and SPIs."

dependencies {
    // @ParamSource on @CurrentUser; apps compile against the annotations anyway.
    api(project(":framework:marlin-annotations"))
    // JSON (ADR 0007). api: apps use Jackson annotations such as @JsonProperty on their DTOs.
    api(platform(libs.jackson.bom))
    api(libs.jackson.databind)
    // YAML config files. implementation: apps only see the flattened Config.
    implementation(libs.snakeyaml.engine)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
