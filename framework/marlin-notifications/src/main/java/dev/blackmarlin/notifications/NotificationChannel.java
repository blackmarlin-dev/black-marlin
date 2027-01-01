package dev.blackmarlin.notifications;

import dev.blackmarlin.core.json.Json;
import java.util.UUID;

/**
 * Sends notifications on one channel (ADR 0101). Marlin has one for push and one for email; an app
 * can replace either with {@code Notifications.Builder.channel(...)}.
 */
@FunctionalInterface
public interface NotificationChannel {

    /**
     * Sends one notification to one account.
     *
     * @return the provider's id for what it sent, or null
     * @throws Skipped when the account can't be reached on this channel, such as no device
     * @throws Failed  when the provider refused it or couldn't be reached
     */
    String send(Outgoing message);

    /**
     * One notification to send.
     *
     * @param id      the notification's id
     * @param account who it's for
     * @param type    its type
     * @param key     what it's about, or null
     * @param content what it says, in the account's language
     * @param data    its record, as JSON
     */
    record Outgoing(UUID id, String account, NotificationType type, String key, Content content, String data) {

        /** The notification's record, read back from its JSON. */
        public Notifiable notification() {
            return Json.read(data, type.javaType());
        }
    }

    /** The account can't be reached on this channel; recorded as skipped, with why. */
    final class Skipped extends RuntimeException {
        public Skipped(String reason) {
            super(reason, null, false, false);
        }
    }

    /** The provider refused it or couldn't be reached; a retryable failure is tried again. */
    final class Failed extends RuntimeException {
        private final boolean retryable;

        public Failed(String reason, boolean retryable, Throwable cause) {
            super(reason, cause);
            this.retryable = retryable;
        }

        /** Whether sending again later may work. */
        public boolean retryable() {
            return retryable;
        }
    }
}
