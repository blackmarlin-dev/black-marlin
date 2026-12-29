package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * A conversation, for {@code typing} and {@code join} on the chat socket.
 *
 * @param conversationId the conversation
 */
public record InConversation(@NotNull UUID conversationId) {
}
