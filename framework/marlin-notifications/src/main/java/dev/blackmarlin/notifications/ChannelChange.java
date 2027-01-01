package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.NotNull;

/**
 * Changes one channel of one type: on or off, how often, or both. What's null stays.
 *
 * @param type      the type, such as {@code order.shipped}
 * @param channel   the channel
 * @param on        whether the account gets the type there, or null to leave it
 * @param frequency one of the frequencies the type offers, or null to leave it
 */
public record ChannelChange(@NotBlank String type, @NotNull Channel channel, Boolean on, Frequency frequency) {
}
