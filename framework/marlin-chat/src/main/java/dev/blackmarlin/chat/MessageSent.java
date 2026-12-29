package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;

/**
 * {@code message.sent}, to the connection that sent a message once it's stored.
 *
 * @param clientId the sender's id for it
 * @param message the stored message, with its id and seq
 */
public record MessageSent(@NotNull String clientId, @NotNull ChatMessage message) {
}
