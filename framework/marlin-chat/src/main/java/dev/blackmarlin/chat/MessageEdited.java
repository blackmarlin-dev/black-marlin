package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * {@code message.edited}: a message's text changed.
 *
 * @param conversationId its conversation
 * @param messageId the message
 * @param seq its seq
 * @param text the new text
 * @param mentions the members it mentions now
 * @param editedAt when it changed
 */
public record MessageEdited(@NotNull UUID conversationId, @NotNull UUID messageId, long seq, @NotNull String text,
                            @NotNull List<String> mentions, @NotNull Instant editedAt) {
}
