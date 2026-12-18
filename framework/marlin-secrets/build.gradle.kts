description = "Secrets: values encrypted with age in secrets-<profile>.yml, decrypted at startup and on reload."

dependencies {
    api(project(":framework:marlin-core"))
    // age (https://age-encryption.org): X25519 recipients and the armored format.
    implementation(libs.jagged.framework)
    implementation(libs.jagged.x25519)
    implementation(libs.snakeyaml.engine)
    // SigV4 and the AWS credentials chain, for AWS Secrets Manager.
    implementation(project(":framework:marlin-aws"))

    // Vault and the other stores in Docker for the store tests.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
