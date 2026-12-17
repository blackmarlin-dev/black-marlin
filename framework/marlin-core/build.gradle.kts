description = "Black Marlin core runtime: app builder, router, container, config, JSON and SPIs."

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
