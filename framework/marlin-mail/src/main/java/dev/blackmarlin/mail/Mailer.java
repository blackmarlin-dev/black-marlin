package dev.blackmarlin.mail;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.spi.ViewRenderer;
import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.Queues;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Sends emails. Provide one in a module ({@code marlin add mail} writes it):
 *
 * <pre>{@code
 * @Provides
 * static Mailer mailer(Config config, Templates templates, Queues queues) {
 *     return Mailer.builder().fromConfig(config).templates(templates).queues(queues).build();
 * }
 * }</pre>
 *
 * <p>Then send now, or through the queue:
 * <pre>{@code
 * mailer.send(Email.to(user.email()).subject("Your sign-in code").text("Your code is " + code));
 *
 * mailer.queue(Email.to(user.email()).subject("Welcome to Acme").template("emails/welcome", Map.of("user", user)));
 * }</pre>
 *
 * <p>{@link #send} waits for the mail server and throws {@link MailException} when it refuses.
 * {@link #queue} renders the email at once, so a template mistake fails here, then a worker sends
 * it: after the transaction commits, with retries when the server is down. Settings, under
 * {@code marlin.mail}: {@code from}, {@code transport} ({@code smtp} or {@code memory}),
 * {@code smtp.*} (see {@link SmtpTransport}), {@code queue} ({@code mail}), {@code redirect-to},
 * {@code max-queued-size} (10MB) and {@code memory.keep} (100).
 */
public final class Mailer implements dev.blackmarlin.core.metrics.MetricsSource {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.mail");

    private final MailTransport transport;
    private final ViewRenderer templates;
    private final Address from;
    private final List<Address> redirectTo;
    private final long maxQueuedSize;
    private final Clock clock;
    private final MailQueue queue;

    private Mailer(Builder b, MailTransport transport) {
        this.transport = transport;
        this.templates = b.templates;
        this.from = b.from;
        this.redirectTo = List.copyOf(b.redirectTo);
        this.maxQueuedSize = b.maxQueuedSize;
        this.clock = b.clock;
        this.queue = b.queues == null ? null : new MailQueue(b.queues, b.queueName, b.config, this);
    }

    public static Builder builder() {
        return new Builder();
    }

    // ---------------------------------------------------------------- sending

    private final java.util.concurrent.atomic.LongAdder sent = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder failedSends = new java.util.concurrent.atomic.LongAdder();

    @Override
    public void registerMetrics(dev.blackmarlin.core.metrics.Metrics metrics) {
        metrics.counter("mail.sends", "Emails handed to the mail server, by result", sent::sum, "result", "sent");
        metrics.counter("mail.sends", "Emails handed to the mail server, by result", failedSends::sum, "result", "failed");
    }

    /**
     * Renders and sends an email now, waiting for the mail server.
     *
     * @return its Message-ID, without the brackets
     * @throws MailException when the server refuses it or can't be reached
     */
    public String send(Email email) {
        MailMessage message = render(email);
        deliver(message);
        return message.id();
    }

    /**
     * Renders an email now and sends it from the {@code mail} queue: once the current transaction
     * commits, with retries (5 attempts, 30 s apart and doubling, unless
     * {@code marlin.queues.mail.*} says otherwise). A server's permanent refusal isn't retried.
     *
     * @return the job's id
     * @throws IllegalStateException when this mailer has no {@code Queues}
     */
    public String queue(Email email) {
        return queue(email, null);
    }

    /**
     * Queues an email with job options, such as a delay or an id that keeps it from being queued
     * twice: {@code mailer.queue(email, job -> job.id("welcome:" + user.id()).delay(Duration.ofHours(1)))}.
     *
     * @return the job's id
     */
    public String queue(Email email, Consumer<Queue.Add<MailMessage>> options) {
        if (queue == null) {
            throw new IllegalStateException("Mailer.queue(...) sends through marlin-queue, but this Mailer has no Queues. Run"
                + " `marlin add queue`, then build the Mailer with .queues(queues) in MailModule; or send now with mailer.send(...).");
        }
        MailMessage message = render(email);
        if (message.size() > maxQueuedSize) {
            throw new IllegalArgumentException("Email \"" + message.subject() + "\" is " + Config.formatSize(message.size())
                + " with its attachments, over marlin.mail.max-queued-size (" + Config.formatSize(maxQueuedSize) + "). A queued"
                + " email is stored in its job: link to large files (marlin-storage's storage.url) instead of attaching them,"
                + " send it now with mailer.send(...), or raise the limit.");
        }
        return queue.add(message, options);
    }

    /**
     * Sends a rendered email now, to the configured transport. The queue's worker calls this; so
     * can code that keeps rendered emails itself.
     */
    public void deliver(MailMessage message) {
        MailMessage out = redirectTo.isEmpty() ? message : redirected(message);
        try {
            transport.send(out);
        } catch (RuntimeException e) {
            failedSends.increment();
            throw e;
        }
        sent.increment();
        LOG.log(System.Logger.Level.DEBUG, () -> "Sent email \"" + out.subject() + "\" (" + out.id() + ") via " + transport.describe());
    }

    /**
     * Builds the email without sending it: sender, Message-ID, the HTML from its template and the
     * text made from the HTML. For previews and tests.
     *
     * @throws IllegalArgumentException when it has no recipient, subject or body
     * @throws IllegalStateException    when it needs a sender or template engine that isn't set up
     */
    public MailMessage render(Email email) {
        Address sender = email.from != null ? email.from : from;
        if (email.to.isEmpty() && email.cc.isEmpty() && email.bcc.isEmpty()) {
            throw new IllegalArgumentException("An email needs a recipient: Email.to(\"ada@example.com\").");
        }
        String recipient = (email.to.isEmpty() ? (email.cc.isEmpty() ? email.bcc : email.cc) : email.to).getFirst().email();
        if (email.subject == null || email.subject.isBlank()) {
            throw new IllegalArgumentException("The email to " + recipient + " needs a subject: .subject(\"...\").");
        }
        if (sender == null) {
            throw new IllegalStateException("Email \"" + email.subject + "\" has no sender. Set marlin.mail.from (MAIL_FROM), such"
                + " as \"Acme <hello@acme.example>\", or call .from(...) on the email.");
        }
        String html = email.html;
        if (email.template != null) {
            if (html != null) {
                throw new IllegalArgumentException("Email \"" + email.subject + "\" has both .html(...) and .template(...); keep one.");
            }
            if (templates == null) {
                throw new IllegalStateException("Email \"" + email.subject + "\" uses template " + email.template + ", but the Mailer"
                    + " has no template engine. Run `marlin add template`, then build the Mailer with .templates(templates) in"
                    + " MailModule.");
            }
            html = templates.render(email.template, email.model);
        }
        String text = email.text != null ? email.text : html != null ? HtmlText.of(html) : null;
        if (html == null && text == null) {
            throw new IllegalArgumentException("Email \"" + email.subject + "\" has no body: add .html(...), .text(...) or"
                + " .template(...).");
        }
        String id = UUID.randomUUID() + "@" + sender.domain();
        return new MailMessage(id, sender, email.to, email.cc, email.bcc, email.replyTo, email.subject, html, text,
            email.attachments, email.headers, clock.instant());
    }

    private MailMessage redirected(MailMessage m) {
        Map<String, String> headers = new LinkedHashMap<>(m.headers());
        headers.put("X-Marlin-Original-To", m.recipients().stream().map(Address::toString).collect(Collectors.joining(", ")));
        return new MailMessage(m.id(), m.from(), redirectTo, List.of(), List.of(), m.replyTo(), m.subject(), m.html(), m.text(),
            m.attachments(), headers, m.createdAt());
    }

    // ---------------------------------------------------------------- looking at it

    /** Where emails go. */
    public MailTransport transport() {
        return transport;
    }

    /**
     * The emails kept in memory, for tests and the Dev UI.
     *
     * @throws IllegalStateException when this mailer sends them elsewhere
     */
    public MemoryTransport memory() {
        if (transport instanceof MemoryTransport memory) {
            return memory;
        }
        throw new IllegalStateException("This Mailer sends with " + transport.describe() + ", so it keeps no emails. Tests keep"
            + " them with marlin.mail.transport: memory in application-test.yml.");
    }

    /** The default sender, {@code marlin.mail.from}. */
    public Optional<Address> from() {
        return Optional.ofNullable(from);
    }

    /** Where every email goes instead of its recipients, from {@code marlin.mail.redirect-to}; empty when off. */
    public List<Address> redirectTo() {
        return redirectTo;
    }

    /** The queue {@link #queue} uses, if this mailer has {@code Queues}. */
    public Optional<String> queueName() {
        return queue == null ? Optional.empty() : Optional.of(queue.name());
    }

    // ---------------------------------------------------------------- building

    /** Settings for a {@link Mailer}. */
    public static final class Builder {

        private Config config;
        private MailTransport transport;
        private ViewRenderer templates;
        private Address from;
        private final List<Address> redirectTo = new ArrayList<>();
        private Queues queues;
        private String queueName = "mail";
        private long maxQueuedSize = 10L * 1024 * 1024;
        private int keep = 100;
        private Clock clock = Clock.systemUTC();

        private Builder() {
        }

        /** Reads {@code marlin.mail.*}. Methods called after this one win. */
        public Builder fromConfig(Config config) {
            this.config = config;
            String sender = config.getString("marlin.mail.from", "").strip();
            if (!sender.isEmpty()) {
                try {
                    this.from = Address.parse(sender);
                } catch (IllegalArgumentException e) {
                    throw new ConfigException("marlin.mail.from: " + e.getMessage());
                }
            }
            redirectTo.clear();
            for (String a : config.getList("marlin.mail.redirect-to")) {
                if (!a.isBlank()) {
                    try {
                        redirectTo.add(Address.parse(a));
                    } catch (IllegalArgumentException e) {
                        throw new ConfigException("marlin.mail.redirect-to: " + e.getMessage());
                    }
                }
            }
            this.queueName = config.getString("marlin.mail.queue", "mail");
            this.maxQueuedSize = config.getSize("marlin.mail.max-queued-size", maxQueuedSize);
            this.keep = config.getInt("marlin.mail.memory.keep", keep);
            return this;
        }

        /** Where emails go, instead of {@code marlin.mail.transport}. */
        public Builder transport(MailTransport transport) {
            this.transport = transport;
            return this;
        }

        /** Renders {@link Email#template} bodies: the app's {@code Templates}. */
        public Builder templates(ViewRenderer templates) {
            this.templates = templates;
            return this;
        }

        /** Lets {@link Mailer#queue} send through these queues, and works on the mail queue. */
        public Builder queues(Queues queues) {
            this.queues = queues;
            return this;
        }

        /** The default sender, instead of {@code marlin.mail.from}. */
        public Builder from(String address) {
            this.from = Address.parse(address);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /**
         * The mailer.
         *
         * @throws ConfigException when no transport is set and config doesn't name one
         */
        public Mailer build() {
            return new Mailer(this, transport != null ? transport : configuredTransport());
        }

        private MailTransport configuredTransport() {
            if (config == null) {
                throw new IllegalStateException("A Mailer needs to know where emails go: call .fromConfig(config), or"
                    + " .transport(new MemoryTransport()) in tests.");
            }
            boolean dev = config.hasProfile("dev");
            String name = config.getString("marlin.mail.transport", "").strip();
            if (name.isEmpty()) {
                if (!config.getString("marlin.mail.smtp.host", "").isBlank()) {
                    name = "smtp";
                } else if (dev || config.hasProfile("test")) {
                    name = "memory";
                } else {
                    throw new ConfigException("Emails have nowhere to go: set marlin.mail.smtp.host (SMTP_HOST) to your mail"
                        + " server, or marlin.mail.transport: memory to keep them in memory.");
                }
            }
            return switch (name) {
                case "smtp" -> SmtpTransport.fromConfig(config);
                case "memory" -> {
                    if (config.hasProfile("prod")) {
                        LOG.log(System.Logger.Level.WARNING, "marlin.mail.transport is memory in the prod profile: emails are"
                            + " kept, not sent. Set it to smtp, with marlin.mail.smtp.host.");
                    }
                    yield new MemoryTransport(keep, dev);
                }
                default -> throw new ConfigException("marlin.mail.transport is '" + name + "'. Use smtp, or memory to keep"
                    + " emails for the Dev UI and tests.");
            };
        }
    }
}
