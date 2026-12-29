package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.NotNull;
import dev.blackmarlin.validation.Size;
import java.util.List;
import java.util.UUID;

/**
 * A message sent on the chat socket: {@code {"type": "send", "data": {...}}}. It needs text,
 * files, or both.
 *
 * @param conversationId the conversation
 * @param clientId the sender's own id for it, up to 64 characters, such as a UUID; sending again
 *     with the same one returns the message stored the first time
 * @param text the text, up to {@code marlin.chat.max-length} characters
 * @param replyTo the id of the message it replies to, in the same conversation
 * @param mentions the members it mentions, by account
 * @param attachments the ids of files uploaded to the conversation, up to 10
 * @param thread the id of a message to reply under, in its thread
 */
public record SendMessage(@NotNull UUID conversationId, @NotBlank @Size(max = 64) String clientId, String text,
                          UUID replyTo, List<String> mentions, List<UUID> attachments, UUID thread) {
}
