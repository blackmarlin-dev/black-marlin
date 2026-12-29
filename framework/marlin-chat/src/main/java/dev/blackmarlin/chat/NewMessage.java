package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;

/**
 * A message sent over HTTP to the conversation in the path.
 *
 * @param clientId the sender's own id for it, up to 64 characters, such as a UUID; sending again
 *     with the same one returns the message stored the first time
 * @param text the text, up to {@code marlin.chat.max-length} characters
 */
public record NewMessage(@NotBlank @Size(max = 64) String clientId, @NotBlank String text) {
}
