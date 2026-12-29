package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Size;

/**
 * A group's new title.
 *
 * @param title up to 200 characters
 */
public record RenameConversation(@NotBlank @Size(max = 200) String title) {
}
