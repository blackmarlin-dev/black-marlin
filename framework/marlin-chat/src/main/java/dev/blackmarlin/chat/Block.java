package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;

/**
 * An account the caller blocked: it can't start a direct conversation with the caller or send in
 * one. Its messages in shared groups stay visible.
 *
 * @param account the blocked account
 * @param blockedAt when
 */
public record Block(@NotNull String account, @NotNull Instant blockedAt) {
}
