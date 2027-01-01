description = "Firebase without the Admin SDK: ID tokens and session cookies as sign-in, App Check on routes, push through FCM, custom tokens and users (ADR 0063)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-security"))
    // Linking Firebase users to accounts, when the app has marlin-accounts and marlin-oauth2's identities.
    compileOnly(project(":framework:marlin-accounts"))
    compileOnly(project(":framework:marlin-oauth2"))
    // Push tokens in the database, and queued pushes with retries, when the app has them.
    compileOnly(project(":framework:marlin-data"))
    compileOnly(project(":framework:marlin-queue"))
    // Roles granted with marlin-access copied into custom claims (RoleClaims).
    compileOnly(project(":framework:marlin-access"))

    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-jdk"))
    testImplementation(project(":framework:marlin-accounts"))
    testImplementation(project(":framework:marlin-oauth2"))
    testImplementation(project(":framework:marlin-data"))
    testImplementation(project(":framework:marlin-queue"))
    testImplementation(project(":framework:marlin-access"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.h2)
}

// The tests run the push tokens controller `marlin add firebase` writes, rendered from the CLI's
// template into this test app's package, so what apps get is what's tested.
val firebaseTemplates = tasks.register<Copy>("firebaseTemplates") {
    from(rootProject.file("cli/templates/firebase")) {
        include("PushTokensController.java")
    }
    into(layout.buildDirectory.dir("generated/sources/firebase-templates/dev/blackmarlin/firebase/app"))
    filter { line: String -> line.replace("{{pkg}}", "dev.blackmarlin.firebase.app") }
}
sourceSets.test {
    java.srcDir(layout.buildDirectory.dir("generated/sources/firebase-templates"))
}
tasks.compileTestJava {
    dependsOn(firebaseTemplates)
}
