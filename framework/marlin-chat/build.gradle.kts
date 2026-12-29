description = "Chat: conversations, ordered messages, delivered and read, unread counts and sync, for marlin add chat (ADR 0099)."

dependencies {
    api(project(":framework:marlin-core"))
    api(project(":framework:marlin-data"))
    api(project(":framework:marlin-sockets"))
    // Files sent in messages.
    api(project(":framework:marlin-storage"))
    // App events for each step, such as ChatEvent.MessageSent.
    api(project(":framework:marlin-events"))

    // An app with a chat socket and controller, wired by the processor and started by the testing kit.
    testAnnotationProcessor(project(":framework:marlin-processor"))
    testImplementation(project(":framework:marlin-style-modules"))
    testImplementation(project(":framework:marlin-testing"))
    testImplementation(project(":framework:marlin-server-helidon"))
    testImplementation(project(":framework:marlin-flyway"))
    // Postgres in Docker: the sync cursor uses Postgres transaction ids.
    testImplementation(project(":framework:marlin-testcontainers"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.postgresql)
    testRuntimeOnly(libs.flyway.postgresql)
}

// The tests run the socket and controller `marlin add chat` writes, rendered from the CLI's templates
// into this test app's package, so what apps get is what's tested.
val chatTemplates = tasks.register<Copy>("chatTemplates") {
    from(rootProject.file("cli/templates/chat")) {
        include("ChatSocket.java", "ChatController.java")
    }
    into(layout.buildDirectory.dir("generated/sources/chat-templates/dev/blackmarlin/chat/app"))
    filter { line: String -> line.replace("{{pkg}}", "dev.blackmarlin.chat.app") }
}
sourceSets.test {
    java.srcDir(layout.buildDirectory.dir("generated/sources/chat-templates"))
}
tasks.compileTestJava {
    dependsOn(chatTemplates)
}
// The migration `marlin add chat` copies into apps, where Flyway finds it in the test app.
tasks.processTestResources {
    from("src/main/resources/dev/blackmarlin/chat/marlin_chat.sql") {
        into("db/migration")
        rename { "V1__marlin_chat.sql" }
    }
}
