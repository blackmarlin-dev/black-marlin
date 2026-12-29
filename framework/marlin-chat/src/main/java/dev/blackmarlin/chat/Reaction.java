package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;

/**
 * One emoji on a message.
 *
 * @param emoji the emoji
 * @param count how many members reacted with it
 * @param mine whether the account reading the message did
 */
public record Reaction(@NotNull String emoji, int count, boolean mine) {
}
