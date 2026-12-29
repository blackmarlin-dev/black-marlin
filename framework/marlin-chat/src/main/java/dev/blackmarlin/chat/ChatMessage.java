package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;
import java.util.UUID;

/**
 * A message in a conversation: text from a member, or a note of what happened to the conversation.
 *
 * @param id the message's id
 * @param conversationId its conversation
 * @param seq its place in the conversation: 1, 2, 3...; a client that sees a gap syncs
 * @param sender who sent it, or who did what it notes
 * @param clientId the sender's own id for it, which a retry repeats; null for notes
 * @param type text, or what happened
 * @param text the text; for {@code RENAMED}, the new title
 * @param about the account an {@code ADDED}, {@code REMOVED}, {@code LEFT} or {@code ROLE} note is
 *     about; null otherwise
 * @param createdAt when it was stored
 */
public record ChatMessage(@NotNull UUID id, @NotNull UUID conversationId, long seq, @NotNull String sender, String clientId,
                          @NotNull Type type, String text, String about, @NotNull Instant createdAt) {

    /** What a message is. Everything but {@code TEXT} is written by the chat itself. */
    public enum Type {
        /** Text a member sent. */
        TEXT,
        /** The group was created. */
        CREATED,
        /** {@code sender} added {@code about}. */
        ADDED,
        /** {@code sender} removed {@code about}. */
        REMOVED,
        /** {@code about} left. */
        LEFT,
        /** {@code sender} renamed the group to {@code text}. */
        RENAMED,
        /** {@code sender} made {@code about} the role in {@code text}. */
        ROLE
    }
}
