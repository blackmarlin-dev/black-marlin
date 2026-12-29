package dev.blackmarlin.chat;

import dev.blackmarlin.validation.NotNull;
import java.time.Instant;

/**
 * The replies under a thread's first message.
 *
 * @param replies how many replies it has
 * @param lastReplyAt when the latest came
 * @param unread replies from others after the reader last read the thread
 */
public record ThreadInfo(int replies, @NotNull Instant lastReplyAt, long unread) {
}
