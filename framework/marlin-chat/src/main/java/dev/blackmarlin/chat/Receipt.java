package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;

/**
 * Whether one member has a message.
 *
 * @param account the member
 * @param delivered whether a device of theirs has received it
 * @param read whether they've read it; null when they hide their reads, or the caller hides theirs
 */
public record Receipt(@NotNull String account, boolean delivered, Boolean read) {
}
