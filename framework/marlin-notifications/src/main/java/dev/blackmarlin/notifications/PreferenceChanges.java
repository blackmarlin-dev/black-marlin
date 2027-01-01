package dev.blackmarlin.notifications;

import java.util.List;

/**
 * Changes to an account's settings. What's left out stays as it is.
 *
 * @param channels   channels to turn on or off, per type
 * @param quietHours every channel's quiet hours, replacing the ones set before; empty for none
 * @param timeZone   the account's time zone, such as {@code Africa/Lagos}
 */
public record PreferenceChanges(List<ChannelChange> channels, List<QuietHours> quietHours, String timeZone) {
}
