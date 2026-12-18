package dev.blackmarlin.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.spi.ViewRenderer;
import dev.blackmarlin.core.tx.Transactions;
import dev.blackmarlin.queue.QueueStore;
import dev.blackmarlin.queue.QueueStore.State;
import dev.blackmarlin.queue.Queues;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MailerTest {

    /** Renders "name" templates as a greeting, like an engine would. */
    static final ViewRenderer TEMPLATES = (template, model) -> switch (template) {
        case "emails/welcome" -> "<h1>Welcome, " + model.get("name") + "</h1><p><a href=\"https://acme.example/start\">Get started</a></p>";
        default -> throw new IllegalArgumentException("No template " + template);
    };

    private final List<Queues> queues = new ArrayList<>();

    @AfterEach
    void stop() {
        queues.forEach(Queues::onStop);
    }

    static Config config(String... args) {
        return Config.load(Path.of("build/no-config"), args, Map.of(), MailerTest.class.getClassLoader());
    }

    private static Mailer memoryMailer() {
        return Mailer.builder().fromConfig(config("--marlin.mail.from=Acme <hello@acme.example>")).transport(new MemoryTransport())
            .templates(TEMPLATES).clock(Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneOffset.UTC)).build();
    }

    @Test
    void sendRendersTheTemplateAndMakesTheTextVersion() {
        Mailer mailer = memoryMailer();

        String id = mailer.send(Email.to("Ada Lovelace <ada@example.com>").bcc("audit@acme.example").subject("Welcome to Acme")
            .template("emails/welcome").with("name", "Ada").header("List-Unsubscribe", "<https://acme.example/u>"));

        MailMessage m = mailer.memory().last();
        assertEquals(id, m.id());
        assertTrue(id.endsWith("@acme.example"), id);
        assertEquals("\"Acme\" <hello@acme.example>", m.from().toString());
        assertEquals(List.of(Address.of("ada@example.com", "Ada Lovelace")), m.to());
        assertTrue(m.sentTo("AUDIT@acme.example"));
        assertEquals("<h1>Welcome, Ada</h1><p><a href=\"https://acme.example/start\">Get started</a></p>", m.html());
        assertEquals("Welcome, Ada\n\nGet started (https://acme.example/start)", m.text());
        assertEquals("<https://acme.example/u>", m.headers().get("List-Unsubscribe"));
        assertEquals(Instant.parse("2026-12-18T10:00:00Z"), m.createdAt());
        assertEquals("https://acme.example/start", m.links().getFirst());
    }

    @Test
    void textOnlyEmailsHaveNoHtml() {
        Mailer mailer = memoryMailer();
        mailer.send(Email.to("ada@example.com").from("security@acme.example").subject("Your code").text("Your code is 123456"));
        MailMessage m = mailer.memory().last();
        assertNull(m.html());
        assertEquals("Your code is 123456", m.text());
        assertEquals("security@acme.example", m.from().email());
    }

    @Test
    void mistakesNameTheFix() {
        Mailer mailer = memoryMailer();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> mailer.send(Email.to(List.of()).subject("x").text("y")))
            .getMessage().contains("needs a recipient"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> mailer.send(Email.to("ada@example.com").text("y")))
            .getMessage().contains("needs a subject"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> mailer.send(Email.to("ada@example.com").subject("Hi")))
            .getMessage().contains("has no body"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> mailer.send(Email.to("ada@example.com").subject("Hi")
            .html("<p>x</p>").template("emails/welcome"))).getMessage().contains("keep one"));

        Mailer noSender = Mailer.builder().transport(new MemoryTransport()).build();
        assertTrue(assertThrows(IllegalStateException.class, () -> noSender.send(Email.to("ada@example.com").subject("Hi").text("x")))
            .getMessage().contains("Set marlin.mail.from"));
        Mailer noTemplates = Mailer.builder().from("hello@acme.example").transport(new MemoryTransport()).build();
        var template = assertThrows(IllegalStateException.class,
            () -> noTemplates.send(Email.to("ada@example.com").subject("Hi").template("emails/welcome")));
        assertTrue(template.getMessage().contains("marlin add template"), template.getMessage());
        var queue = assertThrows(IllegalStateException.class, () -> noTemplates.queue(Email.to("ada@example.com").subject("Hi").text("x")));
        assertTrue(queue.getMessage().contains("marlin add queue"), queue.getMessage());
        assertTrue(assertThrows(ConfigException.class, () -> Mailer.builder().fromConfig(config("--marlin.mail.from=not an address")))
            .getMessage().startsWith("marlin.mail.from:"));
    }

    @Test
    void theTransportComesFromConfig() {
        assertInstanceOf(MemoryTransport.class, Mailer.builder().fromConfig(config("--profile=dev")).build().transport());
        assertInstanceOf(MemoryTransport.class, Mailer.builder().fromConfig(config("--profile=test")).build().transport());
        Mailer smtp = Mailer.builder().fromConfig(config("--marlin.mail.smtp.host=smtp.example.com", "--marlin.mail.smtp.security=tls")).build();
        assertEquals("smtp://smtp.example.com:465 (tls)", smtp.transport().describe());
        assertTrue(assertThrows(IllegalStateException.class, smtp::memory).getMessage().contains("marlin.mail.transport: memory"));

        var nowhere = assertThrows(ConfigException.class, () -> Mailer.builder().fromConfig(config()).build());
        assertTrue(nowhere.getMessage().contains("set marlin.mail.smtp.host"), nowhere.getMessage());
        var unknown = assertThrows(ConfigException.class, () -> Mailer.builder().fromConfig(config("--marlin.mail.transport=pigeon")).build());
        assertTrue(unknown.getMessage().contains("Use smtp, or memory"), unknown.getMessage());
        var security = assertThrows(ConfigException.class, () -> Mailer.builder()
            .fromConfig(config("--marlin.mail.smtp.host=smtp.example.com", "--marlin.mail.smtp.security=maybe")).build());
        assertTrue(security.getMessage().contains("Use starttls"), security.getMessage());
    }

    @Test
    void redirectToSendsEverythingToOneInbox() {
        MemoryTransport memory = new MemoryTransport();
        Mailer mailer = Mailer.builder().fromConfig(config("--marlin.mail.from=hello@acme.example",
            "--marlin.mail.redirect-to=qa@acme.example")).transport(memory).build();

        mailer.send(Email.to("ada@example.com").cc("grace@example.com").bcc("audit@example.com").subject("Hi").text("x"));

        MailMessage m = memory.last();
        assertEquals(List.of(Address.of("qa@acme.example")), m.recipients());
        assertEquals("ada@example.com, grace@example.com, audit@example.com", m.headers().get("X-Marlin-Original-To"));
    }

    private Queues startQueues(Mailer.Builder builder, Config config) {
        Queues q = Queues.builder().fromConfig(config).build();
        builder.queues(q);
        queues.add(q);
        return q;
    }

    @Test
    void queuedEmailsAreRenderedNowAndSentByTheWorker() throws Exception {
        Config config = config("--marlin.mail.from=hello@acme.example");
        MemoryTransport memory = new MemoryTransport();
        Mailer.Builder builder = Mailer.builder().fromConfig(config).transport(memory).templates(TEMPLATES);
        Queues q = startQueues(builder, config);
        Mailer mailer = builder.build();
        q.attach(List.of(), null);
        q.onStart();

        assertThrows(IllegalArgumentException.class, () -> mailer.queue(Email.to("ada@example.com").subject("Hi").template("emails/missing")));
        String job = mailer.queue(Email.to("ada@example.com").subject("Welcome").template("emails/welcome", Map.of("name", "Ada")));

        MailMessage m = memory.await("ada@example.com", Duration.ofSeconds(5));
        assertEquals(job, m.id());
        assertEquals("Welcome, Ada\n\nGet started (https://acme.example/start)", m.text());
        assertEquals("mail", mailer.queueName().orElseThrow());
        assertEquals("marlin-mail (Mailer)", q.worker("mail").orElseThrow().source());
        assertEquals(2, q.concurrency("mail"));
        assertTrue(q.awaitIdle(Duration.ofSeconds(5)));
        QueueStore.View done = q.jobs("mail", State.COMPLETED, 1).getFirst();
        assertEquals(5, done.maxAttempts());
    }

    @Test
    void aQueuedEmailWaitsForTheTransactionToCommit() throws Exception {
        Config config = config("--marlin.mail.from=hello@acme.example");
        MemoryTransport memory = new MemoryTransport();
        Mailer.Builder builder = Mailer.builder().fromConfig(config).transport(memory);
        Queues q = startQueues(builder, config);
        Mailer mailer = builder.build();
        List<Runnable> pending = new ArrayList<>();
        q.attach(List.of(), new Transactions() {
            @Override
            public <T, X extends Throwable> T inTransaction(Work<T, X> work) throws X {
                return work.run();
            }

            @Override
            public void afterCommit(Runnable action) {
                pending.add(action);
            }
        });
        q.onStart();

        mailer.queue(Email.to("ada@example.com").subject("Receipt").text("Thanks"));
        Thread.sleep(100);
        assertTrue(memory.messages().isEmpty());

        pending.forEach(Runnable::run);
        assertEquals("Receipt", memory.await("ada@example.com", Duration.ofSeconds(5)).subject());
    }

    @Test
    void aPermanentRefusalFailsTheJobAtOnceAndATemporaryOneRetries() throws Exception {
        Config config = config("--marlin.mail.from=hello@acme.example", "--marlin.queues.mail.backoff=fixed 10ms");
        AtomicInteger bounces = new AtomicInteger();
        AtomicInteger tries = new AtomicInteger();
        List<String> sent = new CopyOnWriteArrayList<>();
        MailTransport flaky = message -> {
            if (message.sentTo("nobody@example.com")) {
                bounces.incrementAndGet();
                throw new MailException("550 5.1.1 No such user", true);
            }
            if (tries.incrementAndGet() == 1) {
                throw new MailException("421 Try again later", false);
            }
            sent.add(message.subject());
        };
        Mailer.Builder builder = Mailer.builder().fromConfig(config).transport(flaky);
        Queues q = startQueues(builder, config);
        Mailer mailer = builder.build();
        q.attach(List.of(), null);
        q.onStart();

        mailer.queue(Email.to("nobody@example.com").subject("Bounce").text("x"));
        mailer.queue(Email.to("ada@example.com").subject("Retry me").text("x"));
        assertTrue(q.awaitIdle(Duration.ofSeconds(5)));
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!sent.contains("Retry me") && System.nanoTime() < until) {
            Thread.sleep(10);
        }

        assertEquals(List.of("Retry me"), sent);
        assertEquals(2, tries.get());
        assertEquals(1, bounces.get());
        QueueStore.View failed = q.jobs("mail", State.FAILED, 5).getFirst();
        assertEquals(1, failed.attempts());
        assertTrue(failed.error().contains("550 5.1.1 No such user"), failed.error());
    }

    @Test
    void bigQueuedEmailsAreRefused() {
        Config config = config("--marlin.mail.from=hello@acme.example", "--marlin.mail.max-queued-size=1KB");
        Mailer.Builder builder = Mailer.builder().fromConfig(config).transport(new MemoryTransport());
        startQueues(builder, config);
        Mailer mailer = builder.build();
        var e = assertThrows(IllegalArgumentException.class, () -> mailer.queue(Email.to("ada@example.com").subject("Report").text("x")
            .attach("report.csv", new byte[2048], "text/csv")));
        assertTrue(e.getMessage().contains("marlin.mail.max-queued-size"), e.getMessage());
        assertFalse(e.getMessage().contains("null"), e.getMessage());
    }
}
