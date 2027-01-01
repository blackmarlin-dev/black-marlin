package dev.blackmarlin.notifications;

import java.util.List;

/**
 * An account's settings for one notification type, for the settings screen.
 *
 * @param type        the type, such as {@code order.shipped}
 * @param description what it's about
 * @param required    whether it can't be turned off
 * @param urgent      whether it's sent during quiet hours and snoozes
 * @param channels    each channel the type goes to besides the inbox, and whether it's on
 */
public record TypeSetting(String type, String description, boolean required, boolean urgent, List<ChannelSetting> channels) {
}
