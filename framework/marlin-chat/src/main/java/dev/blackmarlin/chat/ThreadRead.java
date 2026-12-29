package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code thread.read}, to the account's own connections: it read a thread up to {@code upTo}.
 *
 * @param conversationId the conversation
 * @param thread the id of the thread's first message
 * @param upTo the highest seq read
 */
public record ThreadRead(@NotNull UUID conversationId, @NotNull UUID thread, long upTo) {
}
