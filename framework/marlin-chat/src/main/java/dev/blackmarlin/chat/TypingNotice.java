package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code chat.typing}, to the other members while someone types. Drop it after 5 seconds without
 * another.
 *
 * @param conversationId the conversation
 * @param account who's typing
 */
public record TypingNotice(@NotNull UUID conversationId, @NotNull String account) {
}
