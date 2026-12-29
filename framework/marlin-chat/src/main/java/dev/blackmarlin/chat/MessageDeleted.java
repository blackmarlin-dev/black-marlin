package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code message.deleted}: a message was deleted for everyone. Show a placeholder in its place.
 *
 * @param conversationId its conversation
 * @param messageId the message
 * @param seq its seq, which stays
 * @param by who deleted it: its sender, or an owner or admin of the group
 * @param deletedAt when
 */
public record MessageDeleted(@NotNull UUID conversationId, @NotNull UUID messageId, long seq, @NotNull String by,
                             @NotNull Instant deletedAt) {
}
