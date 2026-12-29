package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;

/**
 * The account to talk to directly. The pair's conversation is created the first time.
 *
 * @param with the other account
 */
public record NewDirect(@NotBlank String with) {
}
