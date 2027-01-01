package dev.blackmarlin.notifications;

import java.time.Duration;

/**
 * How one notification is delivered, beyond its type's defaults.
 *
 * <pre>{@code
 * notifications.notify(member, new NewMessage(...),
 *     Delivery.key("conversation:" + id).withDelay(Duration.ofSeconds(3)));
 * }</pre>
 *
 * @param key   what the notification is about, such as one conversation or one order: muting the
 *              key mutes it, a newer unread one with the key replaces it, and
 *              {@code withdraw(account, key)} clears it
 * @param delay how long each channel waits before sending, so a notification that stops mattering
 *              meanwhile can be withdrawn; null for none. The inbox has it at once.
 * @param ttl   how long it may wait, for quiet hours or a digest, before it's no longer worth
 *              sending; null for no limit
 */
public record Delivery(String key, Duration delay, Duration ttl) {

    public Delivery {
        if (key != null && (key.isBlank() || key.length() > 200)) {
            throw new IllegalArgumentException("A notification key is blank or longer than 200 characters: \"" + key
                + "\". Use an id such as \"conversation:42\".");
        }
        if (delay != null && (delay.isNegative() || delay.compareTo(Duration.ofDays(1)) > 0)) {
            throw new IllegalArgumentException("A notification's delay is between 0 and a day, not " + delay
                + ". For later, send it later with marlin-queue or a @Scheduled job.");
        }
        if (ttl != null && (ttl.isZero() || ttl.isNegative())) {
            throw new IllegalArgumentException("A notification's time to live is positive, not " + ttl
                + ". Leave it out for no limit.");
        }
    }

    /** Delivery with the type's defaults. */
    public static Delivery defaults() {
        return new Delivery(null, null, null);
    }

    /** Delivery under {@code key}, such as {@code conversation:42}. */
    public static Delivery key(String key) {
        return new Delivery(key, null, null);
    }

    /** Delivery that waits {@code delay} before each channel sends. */
    public static Delivery after(Duration delay) {
        return new Delivery(null, delay, null);
    }

    /** The same delivery under {@code key}. */
    public Delivery withKey(String key) {
        return new Delivery(key, delay, ttl);
    }

    /** The same delivery, waiting {@code delay} before each channel sends. */
    public Delivery withDelay(Duration delay) {
        return new Delivery(key, delay, ttl);
    }

    /** The same delivery, not sent once it has waited longer than {@code ttl}. */
    public Delivery withTtl(Duration ttl) {
        return new Delivery(key, delay, ttl);
    }
}
