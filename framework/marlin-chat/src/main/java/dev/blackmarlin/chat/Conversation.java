package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;
import java.util.UUID;

/**
 * A conversation as one member sees it, with their unread count and where the others are.
 *
 * @param id the conversation's id
 * @param kind direct (two accounts) or group
 * @param title the group's title; null for a direct conversation
 * @param with the other account of a direct conversation; null for a group
 * @param members how many members it has now
 * @param role this member's role
 * @param lastSeq the seq of its latest message
 * @param lastMessage its latest message this member can see; null when there's none
 * @param unread messages after the ones this member has read
 * @param mentions unread messages that mention this member
 * @param deliveredUpTo the highest seq this member's devices have received
 * @param readUpTo the highest seq this member has read
 * @param othersDeliveredUpTo the highest seq every other member has received; null without others
 * @param othersReadUpTo the highest seq every other member has read, counting those who show their
 *     reads; null without them, or when this member hides their own
 * @param left whether this member has left or was removed; it then sees nothing new
 * @param createdAt when it was created
 * @param lastMessageAt when its latest message was sent; null before the first
 */
public record Conversation(@NotNull UUID id, @NotNull Kind kind, String title, String with, int members, @NotNull Role role,
                           long lastSeq,
                           ChatMessage lastMessage, long unread, long mentions, long deliveredUpTo, long readUpTo,
                           Long othersDeliveredUpTo, Long othersReadUpTo, boolean left, @NotNull Instant createdAt,
                           Instant lastMessageAt) {

    Conversation withLastMessage(ChatMessage message) {
        return new Conversation(id, kind, title, with, members, role, lastSeq, message, unread, mentions, deliveredUpTo,
            readUpTo, othersDeliveredUpTo, othersReadUpTo, left, createdAt, lastMessageAt);
    }

    /** Two accounts, one conversation per pair; or a group with a title and roles. */
    public enum Kind {
        DIRECT, GROUP
    }

    /**
     * A member's part in a group: one owner, any number of admins and members. Admins add and
     * remove members and rename the group; the owner also makes and removes admins and can hand the
     * group to someone else. Both members of a direct conversation are members.
     */
    public enum Role {
        OWNER, ADMIN, MEMBER
    }
}
