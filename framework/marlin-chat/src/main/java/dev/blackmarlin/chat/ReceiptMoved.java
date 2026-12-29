package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.util.UUID;

/**
 * {@code message.delivered} or {@code message.read}, to a sender: every other member now has the
 * conversation's messages up to {@code upTo}.
 *
 * @param conversationId the conversation
 * @param upTo the highest seq every other member has received or read
 */
public record ReceiptMoved(@NotNull UUID conversationId, long upTo) {
}
