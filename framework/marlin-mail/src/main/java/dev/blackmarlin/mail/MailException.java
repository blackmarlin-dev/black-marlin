package dev.blackmarlin.mail;

/**
 * An email couldn't be sent. {@link #permanent()} tells whether sending it again can work: a
 * server that answered "no such mailbox" won't change its mind, one that timed out might.
 * Queued emails are retried only when it's false.
 */
public class MailException extends RuntimeException {

    private final boolean permanent;

    public MailException(String message, boolean permanent, Throwable cause) {
        super(message, cause);
        this.permanent = permanent;
    }

    public MailException(String message, boolean permanent) {
        this(message, permanent, null);
    }

    /** Whether sending the same email again would fail the same way. */
    public boolean permanent() {
        return permanent;
    }
}
