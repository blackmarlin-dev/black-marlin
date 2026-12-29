package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.List;
import java.util.UUID;

/**
 * What changed for an account since a cursor, across all its conversations.
 *
 * @param conversations the conversations that changed, as the account sees them now, including
 *     ones it has left; every conversation it's in when there was no cursor
 * @param messages the messages that are new or changed, by conversation and seq. A message can come
 *     twice across syncs; keep one per id
 * @param hidden the ids of messages the account deleted for itself on another device; drop them
 * @param cursor where to start the next sync
 * @param more whether more messages wait: sync again with {@code cursor} straight away
 */
public record ChatSync(@NotNull List<Conversation> conversations, @NotNull List<ChatMessage> messages,
                       @NotNull List<UUID> hidden, @NotNull String cursor, boolean more) {
}
