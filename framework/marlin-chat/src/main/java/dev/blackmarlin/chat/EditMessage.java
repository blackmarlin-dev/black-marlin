package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import java.util.List;

/**
 * New text for a message, within {@code marlin.chat.edit-window} of sending it.
 *
 * @param text the new text
 * @param mentions the members it mentions now
 */
public record EditMessage(@NotBlank String text, List<String> mentions) {
}
