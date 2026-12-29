package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;
import java.util.UUID;

/**
 * A reported message, as moderators see it.
 *
 * @param id the report's id
 * @param conversationId the message's conversation
 * @param messageId the message
 * @param reporter who reported it
 * @param reason why
 * @param sender who sent the message
 * @param text the message's text when it was reported
 * @param createdAt when it was reported
 * @param resolvedAt when a moderator resolved it; null while it's open
 * @param resolvedBy who resolved it
 * @param resolution what they decided
 */
public record Report(@NotNull UUID id, @NotNull UUID conversationId, @NotNull UUID messageId, @NotNull String reporter,
                     String reason, @NotNull String sender, String text, @NotNull Instant createdAt, Instant resolvedAt,
                     String resolvedBy, String resolution) {
}
