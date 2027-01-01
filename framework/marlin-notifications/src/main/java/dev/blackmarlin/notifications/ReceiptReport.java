package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.NotNull;

/**
 * What a client reports about a notification it got: delivered or opened.
 *
 * @param receipt what happened
 * @param channel how it came: {@code PUSH}, the default, or {@code IN_APP} for the live inbox
 */
public record ReceiptReport(@NotNull Receipt receipt, Channel channel) {

    /** The channel, {@code PUSH} when the client didn't say. */
    public Channel channelOrPush() {
        return channel == null ? Channel.PUSH : channel;
    }
}
