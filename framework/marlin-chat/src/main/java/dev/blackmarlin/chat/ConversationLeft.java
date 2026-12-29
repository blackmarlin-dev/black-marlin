package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code conversation.left}, to an account that left or was removed: it sees nothing new there.
 *
 * @param conversationId the conversation
 */
public record ConversationLeft(@NotNull UUID conversationId) {
}
