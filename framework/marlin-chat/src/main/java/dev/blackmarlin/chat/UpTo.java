package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import dev.blackmarlin.validation.PositiveOrZero;
import java.util.UUID;

/**
 * How far a member's devices have received ({@code delivered}) or shown ({@code read}) a
 * conversation. It only moves forward.
 *
 * @param conversationId the conversation
 * @param seq the highest seq received or shown
 */
public record UpTo(@NotNull UUID conversationId, @PositiveOrZero long seq) {
}
