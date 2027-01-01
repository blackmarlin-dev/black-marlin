package dev.blackmarlin.notifications;

import java.time.Instant;
import java.util.UUID;

/**
 * One notification in an account's inbox.
 *
 * @param id        its id, for marking it read
 * @param type      its type, such as {@code order.shipped}
 * @param key       what it's about, such as {@code conversation:42}, or null
 * @param title     what it says
 * @param body      more, or null
 * @param link      what it opens, or null
 * @param image     an image, or null
 * @param data      the notification's record, as JSON: its fields depend on the type
 * @param count     how many notifications with its key it stands for, itself included
 * @param createdAt when it was sent
 * @param readAt    when the account read it, or null while unread
 */
public record InboxItem(UUID id, String type, String key, String title, String body, String link, String image,
                        Object data, int count, Instant createdAt, Instant readAt) {
}
