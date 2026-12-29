package dev.blackmarlin.chat;

import dev.blackmarlin.core.http.Upload;
import dev.blackmarlin.validation.MaxSize;
import dev.blackmarlin.validation.NotNull;

/**
 * A file uploaded through the app, to send in a message. Chat checks its size and type against
 * {@code marlin.chat.attachments.max-size} and {@code types}; larger files than 100 MB go
 * straight to storage with a signed link.
 *
 * @param file the file
 */
public record AttachmentForm(@NotNull @MaxSize("100MB") Upload file) {
}
