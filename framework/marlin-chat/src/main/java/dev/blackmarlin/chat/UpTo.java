package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import dev.blackmarlin.validation.PositiveOrZero;
import java.util.UUID;

/**
 * How far a member's devices have received ({@code delivered}) or shown ({@code read}) a
 * conversation, or with {@code thread}, how far they've read one thread. It only moves forward.
 *
 * @param conversationId the conversation
 * @param seq the highest seq received or shown
 * @param thread for {@code read}: the id of a thread's first message, to mark that thread read up
 *     to {@code seq} instead of the conversation
 */
public record UpTo(@NotNull UUID conversationId, @PositiveOrZero long seq, UUID thread) {

    /** The conversation up to {@code seq}. */
    public UpTo(UUID conversationId, long seq) {
        this(conversationId, seq, null);
    }
}
