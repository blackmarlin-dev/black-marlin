package dev.blackmarlin.notifications;

import java.util.List;

/**
 * An account's settings for one notification type, for the settings screen.
 *
 * @param type        the type, such as {@code order.shipped}
 * @param description what it's about
 * @param required    whether it can't be turned off
 * @param urgent      whether it's sent during quiet hours, snoozes and caps
 * @param frequencies how often the account may choose to get it
 * @param channels    each channel the type goes to besides the inbox, whether it's on, and how often
 */
public record TypeSetting(String type, String description, boolean required, boolean urgent, List<Frequency> frequencies,
                          List<ChannelSetting> channels) {
}
