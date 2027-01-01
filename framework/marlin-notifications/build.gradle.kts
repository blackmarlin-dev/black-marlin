description = "Notifications: @Notification records, an inbox, push and email, and each account's settings, for marlin add notifications (ADR 0101)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-data"))
    // @NotBlank and the rest on the request records.
    api(project(":framework:marlin-annotations"))
    // Each channel is used only when the app has the module: push, email and the queue.
    compileOnly(project(":framework:marlin-firebase"))
    compileOnly(project(":framework:marlin-mail"))
    compileOnly(project(":framework:marlin-queue"))

    // An app with notification types and the controller `marlin add notifications` writes.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-helidon"))
    testImplementation(project(":framework:marlin-flyway"))
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(project(":framework:marlin-firebase"))
    testImplementation(project(":framework:marlin-mail"))
    testImplementation(project(":framework:marlin-queue"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
    testRuntimeOnly(libs.flyway.postgresql)
}

// The tests run the controller `marlin add notifications` writes, rendered from the CLI's templates
// into this test app's package, so what apps get is what's tested.
val notificationTemplates = tasks.register<Copy>("notificationTemplates") {
    from(rootProject.file("cli/templates/notifications")) {
        include("NotificationsController.java")
    }
    into(layout.buildDirectory.dir("generated/sources/notification-templates/dev/blackmarlin/notifications/app"))
    filter { line: String -> line.replace("{{pkg}}", "dev.blackmarlin.notifications.app") }
}
sourceSets.test {
    java.srcDir(layout.buildDirectory.dir("generated/sources/notification-templates"))
}
tasks.compileTestJava {
    dependsOn(notificationTemplates)
}
// The migration `marlin add notifications` copies into apps, where Flyway finds it in the test app.
tasks.processTestResources {
    from("src/main/resources/dev/blackmarlin/notifications/marlin_notifications.sql") {
        into("db/migration")
        rename { "V1__marlin_notifications.sql" }
    }
}
