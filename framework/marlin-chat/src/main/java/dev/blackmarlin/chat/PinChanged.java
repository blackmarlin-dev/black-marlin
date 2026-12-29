package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code message.pinned}: a message was pinned or unpinned.
 *
 * @param conversationId the conversation
 * @param messageId the message
 * @param pinned true when pinned, false when unpinned
 * @param by who did it
 */
public record PinChanged(@NotNull UUID conversationId, @NotNull UUID messageId, boolean pinned, @NotNull String by) {
}
