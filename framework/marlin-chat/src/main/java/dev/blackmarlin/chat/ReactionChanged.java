package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code message.reaction}: a member added or took back a reaction.
 *
 * @param conversationId the conversation
 * @param messageId the message
 * @param seq its seq
 * @param account who reacted
 * @param emoji the emoji
 * @param added true when added, false when taken back
 * @param count how many members have that emoji on the message now
 */
public record ReactionChanged(@NotNull UUID conversationId, @NotNull UUID messageId, long seq, @NotNull String account,
                              @NotNull String emoji, boolean added, int count) {
}
