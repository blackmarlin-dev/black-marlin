package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;

/**
 * An emoji to react to a message with.
 *
 * @param emoji the emoji, up to 32 characters without spaces
 */
public record NewReaction(@NotBlank @Size(max = 32) String emoji) {
}
