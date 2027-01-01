package dev.blackmarlin.notifications;

/**
 * Whether one channel is on for a type, and how often.
 *
 * @param channel   the channel
 * @param on        whether the account gets the type there
 * @param frequency at once, or gathered into a digest
 */
public record ChannelSetting(Channel channel, boolean on, Frequency frequency) {
}
