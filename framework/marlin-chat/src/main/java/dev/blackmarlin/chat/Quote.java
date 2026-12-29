package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * The message a reply answers, as it is now, so a client can show it above the reply.
 *
 * @param id its id
 * @param seq its seq; a client that has it can scroll to it
 * @param sender who sent it
 * @param text up to its first 200 characters; null once deleted, or when it had only files
 * @param deleted whether it was deleted for everyone
 */
public record Quote(@NotNull UUID id, long seq, @NotNull String sender, String text, boolean deleted) {
}
