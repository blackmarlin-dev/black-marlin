package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;

/**
 * An earlier text of a message, kept for moderators when it was edited or deleted.
 *
 * @param version 1 for the first text, then up
 * @param text the text it had
 * @param replacedAt when it changed
 */
public record MessageVersion(int version, String text, @NotNull Instant replacedAt) {
}
