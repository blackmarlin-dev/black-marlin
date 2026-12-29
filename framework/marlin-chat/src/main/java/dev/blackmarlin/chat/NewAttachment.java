package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.PositiveOrZero;
import dev.blackmarlin.validation.Size;

/**
 * A file a client will upload straight to storage, with a signed link, to send in a message.
 *
 * @param name the file's name
 * @param contentType its type; the link takes only a file of this type
 * @param size its size in bytes
 */
public record NewAttachment(@NotBlank @Size(max = 255) String name, @NotBlank @Size(max = 200) String contentType,
                            @PositiveOrZero long size) {
}
