package dev.blackmarlin.mail;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Keeps emails instead of sending them: in the dev profile, where the Dev UI shows them, and in
 * tests, which read them back.
 *
 * <pre>{@code
 * @Test
 * void signupSendsAWelcomeEmail(TestClient client, Mailer mailer) {
 *     client.post("/signup", new Signup("ada@example.com"));
 *
 *     MailMessage mail = mailer.memory().await(m -> m.sentTo("ada@example.com"), Duration.ofSeconds(5));
 *     assertEquals("Welcome to Acme", mail.subject());
 * }
 * }</pre>
 *
 * <p>It keeps the last {@code marlin.mail.memory.keep} emails (100).
 */
public final class MemoryTransport implements MailTransport {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.mail");

    private final Deque<MailMessage> messages = new ArrayDeque<>();
    private final int keep;
    private final boolean log;

    /** Keeps the last 100 emails, quietly. */
    public MemoryTransport() {
        this(100, false);
    }

    /**
     * @param keep how many emails to keep; older ones are dropped
     * @param log  whether to log a line for each email, as the dev profile does
     */
    public MemoryTransport(int keep, boolean log) {
        if (keep < 1) {
            throw new IllegalArgumentException("marlin.mail.memory.keep is at least 1, not " + keep + ".");
        }
        this.keep = keep;
        this.log = log;
    }

    @Override
    public void send(MailMessage message) {
        synchronized (messages) {
            messages.addLast(message);
            while (messages.size() > keep) {
                messages.removeFirst();
            }
            messages.notifyAll();
        }
        if (log) {
            LOG.log(System.Logger.Level.INFO, "Kept email \"" + message.subject() + "\" to "
                + String.join(", ", message.recipients().stream().map(Address::email).toList())
                + " instead of sending it (marlin.mail.transport is memory). See it in the Dev UI: /_marlin#mail");
        }
    }

    @Override
    public String describe() {
        return "memory";
    }

    /** The emails kept, oldest first. */
    public List<MailMessage> messages() {
        synchronized (messages) {
            return List.copyOf(messages);
        }
    }

    /** The emails sent to {@code email} (as to, cc or bcc), oldest first. */
    public List<MailMessage> to(String email) {
        return messages().stream().filter(m -> m.sentTo(email)).toList();
    }

    /**
     * The newest email.
     *
     * @throws IllegalStateException when none was sent
     */
    public MailMessage last() {
        synchronized (messages) {
            if (messages.isEmpty()) {
                throw new IllegalStateException("No email was sent. Queued emails are sent by a worker: use await(...) to wait"
                    + " for them.");
            }
            return messages.getLast();
        }
    }

    /** The email with Message-ID {@code id}. */
    public Optional<MailMessage> find(String id) {
        return messages().stream().filter(m -> m.id().equals(id)).findFirst();
    }

    /**
     * Waits for an email that matches, such as one a queue's worker sends.
     *
     * @return the newest email that matches
     * @throws IllegalStateException when none arrives within {@code timeout}
     */
    public MailMessage await(Predicate<MailMessage> match, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (messages) {
            while (true) {
                Optional<MailMessage> found = messages.reversed().stream().filter(match).findFirst();
                if (found.isPresent()) {
                    return found.get();
                }
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    throw new IllegalStateException("No matching email arrived within " + timeout.toMillis() + " ms. Sent: "
                        + messages.stream().map(m -> "\"" + m.subject() + "\" to " + m.to()).toList()
                        + ". Queued emails need the app's Queues to be running a worker for marlin.mail.queue.");
                }
                try {
                    messages.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for an email.", e);
                }
            }
        }
    }

    /** Waits for an email to {@code email}. */
    public MailMessage await(String email, Duration timeout) {
        return await(m -> m.sentTo(email), timeout);
    }

    /** Forgets the kept emails. */
    public void clear() {
        synchronized (messages) {
            messages.clear();
        }
    }
}
