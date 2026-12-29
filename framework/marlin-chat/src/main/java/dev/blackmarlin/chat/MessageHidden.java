package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code message.hidden}, to the account's own connections: it deleted a message for itself.
 *
 * @param conversationId its conversation
 * @param messageId the message
 */
public record MessageHidden(@NotNull UUID conversationId, @NotNull UUID messageId) {
}
