package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.Min;
import dev.blackmarlin.validation.NotNull;

/**
 * At most {@code perDay} notifications a day on a channel, for the account, whatever sends them.
 * The rest of the day goes into the next daily digest. Urgent types still go.
 */
public record Cap(@NotNull Channel channel, @Min(1) int perDay) {
}
