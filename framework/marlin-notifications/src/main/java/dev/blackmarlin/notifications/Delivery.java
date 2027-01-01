package dev.blackmarlin.notifications;

/**
 * How one notification is delivered, beyond its type's defaults.
 *
 * <pre>{@code
 * notifications.notify(member, new NewMessage(...), Delivery.key("conversation:" + id));
 * }</pre>
 *
 * @param key what the notification is about, such as one conversation or one order: muting the
 *            key mutes it, and on devices one with the same key replaces the last
 */
public record Delivery(String key) {

    public Delivery {
        if (key != null && (key.isBlank() || key.length() > 200)) {
            throw new IllegalArgumentException("A notification key is blank or longer than 200 characters: \"" + key
                + "\". Use an id such as \"conversation:42\".");
        }
    }

    /** Delivery with the type's defaults. */
    public static Delivery defaults() {
        return new Delivery(null);
    }

    /** Delivery under {@code key}, such as {@code conversation:42}. */
    public static Delivery key(String key) {
        return new Delivery(key);
    }
}
