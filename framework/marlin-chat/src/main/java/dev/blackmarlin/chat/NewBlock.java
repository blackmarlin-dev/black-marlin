package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;

/**
 * An account to block.
 *
 * @param account the account
 */
public record NewBlock(@NotBlank String account) {
}
