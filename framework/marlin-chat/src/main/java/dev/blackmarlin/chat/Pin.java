package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;

/**
 * A pinned message.
 *
 * @param message the message
 * @param pinnedBy who pinned it
 * @param pinnedAt when
 */
public record Pin(@NotNull ChatMessage message, @NotNull String pinnedBy, @NotNull Instant pinnedAt) {
}
