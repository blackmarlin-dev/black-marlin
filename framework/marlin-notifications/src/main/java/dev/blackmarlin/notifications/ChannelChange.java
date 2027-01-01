package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.NotNull;

/** Turns one channel on or off for one type. */
public record ChannelChange(@NotBlank String type, @NotNull Channel channel, boolean on) {
}
