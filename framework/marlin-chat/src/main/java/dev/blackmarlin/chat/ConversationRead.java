package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code conversation.read}, to an account's connections when it reads on one of them, so the
 * others clear the unread count too.
 *
 * @param conversationId the conversation
 * @param readUpTo the highest seq the account has read
 * @param unread what's still unread
 */
public record ConversationRead(@NotNull UUID conversationId, long readUpTo, long unread) {
}
