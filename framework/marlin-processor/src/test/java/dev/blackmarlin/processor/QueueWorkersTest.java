package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Worker: the wiring that registers it, and the mistakes the build catches. */
class QueueWorkersTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.queue.*;
        import java.util.List;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A Mailer service with {@code body}, listed in a module, and an Email record. */
    private static Compilation mailer(String body) {
        return compile("Email", "public record Email(String to) {}",
            "Mailer", "public class Mailer {\n" + body + "\n}",
            "AppModule", "@Module(providers = Mailer.class)\npublic final class AppModule {}");
    }

    @Test
    void theWiringRegistersEachWorker() {
        Compilation c = mailer("""
            @Worker("emails") public void send(Email email) {}
            @Worker(value = "digests", concurrency = 4) public void digest(Email email, QueueJob job) {}
            public record Reminder(String text) {}
            @Worker("reminders") public void remind(Reminder reminder) {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains(String.join("\n",
            "        dev.blackmarlin.queue.Workers.of(c).worker(\"emails\", shop.Email.class,",
            "            (queuePayload, queueJob) -> mailer.send(queuePayload), \"Mailer#send\", 1);")), wiring);
        assertTrue(wiring.contains("(queuePayload, queueJob) -> mailer.digest(queuePayload, queueJob), \"Mailer#digest\", 4);"), wiring);
        assertTrue(wiring.contains(".worker(\"reminders\", shop.Mailer.Reminder.class,"), wiring);
    }

    @Test
    void aWorkerIsPublic() {
        mailer("@Worker(\"emails\") void send(Email email) {}").assertError("@Worker method Mailer.send must be public and not static");
    }

    @Test
    void aWorkerIsNotStatic() {
        mailer("@Worker(\"emails\") public static void send(Email email) {}")
            .assertError("@Worker method Mailer.send must be public and not static");
    }

    @Test
    void aWorkerTakesThePayload() {
        mailer("@Worker(\"emails\") public void send() {}")
            .assertError("Mailer.send is a @Worker, so it takes the job's payload, and optionally a QueueJob");
        mailer("@Worker(\"emails\") public void send(Email email, String extra) {}")
            .assertError("Mailer.send is a @Worker, so it takes the job's payload, and optionally a QueueJob: send(Email email) or"
                + " send(Email email, QueueJob job).");
        mailer("@Worker(\"emails\") public void send(Email job, String extra) {}")
            .assertError("send(Email job) or send(Email job, QueueJob queued).");
    }

    @Test
    void thePayloadComesFirst() {
        mailer("@Worker(\"emails\") public void send(QueueJob job) {}").assertError("Mailer.send takes the QueueJob first");
    }

    @Test
    void aPayloadIsAPlainClass() {
        mailer("@Worker(\"emails\") public void send(List<Email> emails) {}")
            .assertError("Mailer.send takes a List<Email> payload. Payloads are read back from JSON by their class");
        mailer("@Worker(\"emails\") public void send(int count) {}").assertError("Mailer.send takes an int payload");
    }

    @Test
    void queueNamesAreChecked() {
        mailer("@Worker(\"e mails\") public void send(Email email) {}")
            .assertError("@Worker on Mailer.send: \"e mails\" isn't a queue name");
    }

    @Test
    void concurrencyIsNotNegative() {
        mailer("@Worker(value = \"emails\", concurrency = -1) public void send(Email email) {}")
            .assertError("@Worker on Mailer.send: concurrency is -1");
    }

    @Test
    void aQueueHasOneWorker() {
        mailer("@Worker(\"emails\") public void a(Email email) {}\n@Worker(\"emails\") public void b(Email email) {}")
            .assertError("Queue emails has two workers: Mailer.a and Mailer.b");
    }

    @Test
    void workersGoOnProvidersNotControllers() {
        compile("Email", "public record Email(String to) {}",
            "Admin", "@Controller(\"/admin\") @Public\npublic class Admin {\n@Get public String hi() { return \"hi\"; }\n"
                + "@Worker(\"emails\") public void send(Email email) {}\n}",
            "AppModule", "@Module(controllers = Admin.class)\npublic final class AppModule {}")
            .assertError("@Worker goes on a provider, not a controller");
    }

    @Test
    void aWorkerClassNoModuleListsIsAWarning() {
        Compilation c = compile("Email", "public record Email(String to) {}",
            "Mailer", "public class Mailer {\n@Worker(\"emails\") public void send(Email email) {}\n}",
            "AppModule", "@Module\npublic final class AppModule {}");
        c.assertSucceeded();
        c.assertWarning("Mailer has @Worker methods but no @Module lists it in providers, so their jobs never run");
    }
}
