package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A message in a conversation: text and files from a member, or a note of what happened to the
 * conversation.
 *
 * @param id the message's id
 * @param conversationId its conversation
 * @param seq its place in the conversation: 1, 2, 3...; a client that sees a gap syncs
 * @param sender who sent it, or who did what it notes
 * @param clientId the sender's own id for it, which a retry repeats; null for notes
 * @param type text, or what happened
 * @param text the text; for {@code RENAMED}, the new title; null once deleted, and for files
 *     sent without text
 * @param about the account an {@code ADDED}, {@code REMOVED}, {@code LEFT} or {@code ROLE} note is
 *     about; null otherwise
 * @param replyTo the message it replies to, as it is now; null when it isn't a reply; for
 *     {@code PINNED}, the message pinned
 * @param thread the id of the first message of the thread it's in; null in the main conversation
 * @param replies on a thread's first message: its replies; null when it has none
 * @param pinned whether it's pinned in its conversation
 * @param mentions the accounts it mentions
 * @param attachments the files sent with it
 * @param reactions each emoji members reacted with, how many did and whether the reader did
 * @param createdAt when it was stored
 * @param editedAt when its text last changed; null when it never did
 * @param deletedAt when it was deleted for everyone; null when it wasn't
 */
public record ChatMessage(@NotNull UUID id, @NotNull UUID conversationId, long seq, @NotNull String sender, String clientId,
                          @NotNull Type type, String text, String about, Quote replyTo, UUID thread, ThreadInfo replies,
                          boolean pinned, @NotNull List<String> mentions, @NotNull List<Attachment> attachments,
                          @NotNull List<Reaction> reactions, @NotNull Instant createdAt, Instant editedAt,
                          Instant deletedAt) {

    /** A note, or text without replies, mentions, files or reactions. */
    static ChatMessage of(UUID id, UUID conversationId, long seq, String sender, String clientId, Type type, String text,
                          String about, Instant createdAt) {
        return new ChatMessage(id, conversationId, seq, sender, clientId, type, text, about, null, null, null, false,
            List.of(), List.of(), List.of(), createdAt, null, null);
    }

    ChatMessage withExtras(List<Attachment> attachments, List<Reaction> reactions) {
        return new ChatMessage(id, conversationId, seq, sender, clientId, type, text, about, replyTo, thread, replies,
            pinned, mentions, attachments, reactions, createdAt, editedAt, deletedAt);
    }

    ChatMessage withThread(ThreadInfo replies, boolean pinned) {
        return new ChatMessage(id, conversationId, seq, sender, clientId, type, text, about, replyTo, thread, replies,
            pinned, mentions, attachments, reactions, createdAt, editedAt, deletedAt);
    }

    /** What a message is. Everything but {@code TEXT} is written by the chat itself. */
    public enum Type {
        /** Text or files a member sent. */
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
        ROLE,
        /** {@code sender} pinned the message in {@code replyTo}. */
        PINNED
    }
}
