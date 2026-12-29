package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;

/**
 * A member of a conversation, with where they are in it and whether they're online.
 *
 * @param account the member's account
 * @param role their role
 * @param joinedAt when they joined
 * @param deliveredUpTo the highest seq their devices have received
 * @param readUpTo the highest seq they've read; null when they hide their reads, or the caller
 *     hides theirs
 * @param online whether they have a connection to the chat socket now
 * @param status their status while online, such as {@code away}; null when offline
 * @param lastSeen when their last connection closed; null if never, or while online
 */
public record ChatMember(@NotNull String account, @NotNull Conversation.Role role, @NotNull Instant joinedAt,
                         long deliveredUpTo, Long readUpTo,
                         boolean online, String status, Instant lastSeen) {
}
