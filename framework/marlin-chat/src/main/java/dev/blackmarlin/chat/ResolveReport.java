package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;

/**
 * A moderator's decision on a report.
 *
 * @param resolution what they decided, such as "no action" or "deleted: spam"
 * @param deleteMessage whether to delete the message for everyone
 */
public record ResolveReport(@NotBlank @Size(max = 500) String resolution, boolean deleteMessage) {
}
