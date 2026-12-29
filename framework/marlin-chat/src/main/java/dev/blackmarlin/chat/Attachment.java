package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * A file sent, or about to be sent, in a message. Members download it from
 * {@code GET /chat/conversations/{conversationId}/attachments/{id}}.
 *
 * @param id its id, which a message refers to in {@code attachments}
 * @param conversationId its conversation
 * @param name the file's name as uploaded
 * @param contentType its type, such as {@code image/png}
 * @param size its size in bytes
 */
public record Attachment(@NotNull UUID id, @NotNull UUID conversationId, @NotNull String name, @NotNull String contentType,
                         long size) {
}
