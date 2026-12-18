package dev.blackmarlin.mail;

/**
 * Delivers rendered emails: {@link SmtpTransport} to a mail server, {@link MemoryTransport} to a
 * list for development and tests. Implement it for a provider's HTTP API and pass it to
 * {@link Mailer.Builder#transport}.
 */
public interface MailTransport {

    /**
     * Sends {@code message} to all its recipients.
     *
     * @throws MailException when it isn't sent; {@link MailException#permanent()} tells whether
     *                       trying again can help
     */
    void send(MailMessage message);

    /** Where it sends, for logs and the Dev UI, such as {@code smtp://smtp.example.com:587}. */
    default String describe() {
        return getClass().getSimpleName();
    }
}
