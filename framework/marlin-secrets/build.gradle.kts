description = "Secrets: values encrypted with age in secrets-<profile>.yml, decrypted at startup and on reload."

dependencies {
    api(project(":framework:marlin-core"))
    // age (https://age-encryption.org): X25519 recipients and the armored format.
    implementation(libs.jagged.framework)
    implementation(libs.jagged.x25519)
    implementation(libs.snakeyaml.engine)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
