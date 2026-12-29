package dev.blackmarlin.chat;

import dev.blackmarlin.validation.Size;

/**
 * A message reported to moderators.
 *
 * @param reason why, in the reporter's words, up to 500 characters
 */
public record NewReport(@Size(max = 500) String reason) {
}
