package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;
import java.time.Instant;

/**
 * Notifications with one key, such as one conversation, not sent anywhere but the inbox.
 *
 * @param key   the key, such as {@code conversation:42}
 * @param until when the mute ends, or null for good
 */
public record Mute(@NotBlank @Size(max = 200) String key, Instant until) {
}
