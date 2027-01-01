package dev.blackmarlin.notifications;

import dev.blackmarlin.core.json.Json;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Sends notifications on one channel (ADR 0101). Marlin has one for push and one for email; an app
 * can replace either with {@code Notifications.Builder.channel(...)}.
 */
@FunctionalInterface
public interface NotificationChannel {

    /**
     * Sends one notification, or one digest, to one account.
     *
     * @return the provider's id for what it sent, or null
     * @throws Skipped when the account can't be reached on this channel, such as no device
     * @throws Bounced when the address doesn't exist, so the channel stops until it's fixed
     * @throws Failed  when the provider refused it or couldn't be reached
     */
    String send(Outgoing message);

    /**
     * Clears withdrawn or read notifications from the account's devices, where the channel can,
     * such as a silent push. By default, nothing.
     */
    default void withdraw(Withdrawal withdrawal) {
    }

    /**
     * One notification, or one digest, to send.
     *
     * @param id        the notification's id, or the digest's
     * @param account   who it's for
     * @param type      its type, or null for a digest
     * @param key       what it's about, or null
     * @param content   what it says, in the account's language
     * @param data      its record, as JSON, or null for a digest
     * @param count     how many notifications with its key it stands for
     * @param unread    the account's unread count, for a badge
     * @param expiresAt when it's no longer worth showing, or null
     * @param items     a digest's notifications, or empty for one notification
     */
    record Outgoing(UUID id, String account, NotificationType type, String key, Content content, String data, int count,
                    long unread, Instant expiresAt, List<InboxItem> items) {

        public Outgoing {
            items = items == null ? List.of() : List.copyOf(items);
        }

        /** Whether it's a digest of {@link #items}, rather than one notification. */
        public boolean digest() {
            return type == null;
        }

        /** The notification's record, read back from its JSON; null for a digest. */
        public Notifiable notification() {
            return type == null ? null : Json.read(data, type.javaType());
        }

        /** How long until it expires, at {@code now}; null for no limit. */
        public Duration ttl(Instant now) {
            return expiresAt == null ? null : Duration.between(now, expiresAt).isNegative() ? Duration.ZERO
                : Duration.between(now, expiresAt);
        }
    }

    /** The account can't be reached on this channel; recorded as skipped, with why. */
    final class Skipped extends RuntimeException {
        public Skipped(String reason) {
            super(reason, null, false, false);
        }
    }

    /**
     * The account's address on this channel doesn't exist, such as an email the receiving server
     * says has no mailbox. Recorded as bounced, and the channel is skipped for the account until
     * {@code Notifications.clearBounce(account, channel)}.
     */
    final class Bounced extends RuntimeException {
        public Bounced(String reason, Throwable cause) {
            super(reason, cause);
        }
    }

    /** The provider refused it or couldn't be reached; a retryable failure is tried again. */
    final class Failed extends RuntimeException {
        private final boolean retryable;
        private final Duration retryAfter;

        public Failed(String reason, boolean retryable, Throwable cause) {
            this(reason, retryable, null, cause);
        }

        /** A failure the provider said to try again after {@code retryAfter}, such as HTTP 429's Retry-After. */
        public Failed(String reason, boolean retryable, Duration retryAfter, Throwable cause) {
            super(reason, cause);
            this.retryable = retryable;
            this.retryAfter = retryAfter;
        }

        /** Whether sending again later may work. */
        public boolean retryable() {
            return retryable;
        }

        /** How long the provider asked to wait before trying again, or null. */
        public Duration retryAfter() {
            return retryAfter;
        }
    }
}
