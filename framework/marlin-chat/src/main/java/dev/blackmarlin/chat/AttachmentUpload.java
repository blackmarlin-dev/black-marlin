package dev.blackmarlin.chat;

import dev.blackmarlin.storage.PresignedUpload;
import dev.blackmarlin.validation.NotNull;

/**
 * A file waiting to be uploaded: send {@code upload.method()} to {@code upload.url()} with
 * {@code upload.headers()} and the file as the body, then send a message with
 * {@code attachment.id()}.
 *
 * @param attachment the file, which a message refers to by id
 * @param upload where and how to upload it
 */
public record AttachmentUpload(@NotNull Attachment attachment, @NotNull PresignedUpload upload) {
}
