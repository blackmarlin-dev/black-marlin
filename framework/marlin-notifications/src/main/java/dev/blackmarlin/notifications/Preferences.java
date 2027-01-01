package dev.blackmarlin.notifications;

import java.time.Instant;
import java.util.List;

/**
 * An account's notification settings: every type the app has, with its channels, and the quiet
 * hours, snooze and mutes that apply to all of them.
 *
 * @param types        each type and its channels
 * @param quietHours   the daily windows when a channel holds notifications
 * @param timeZone     the account's time zone for quiet hours, such as {@code Africa/Lagos}
 * @param snoozedUntil when the account's snooze ends, or null
 * @param mutes        the keys muted
 */
public record Preferences(List<TypeSetting> types, List<QuietHours> quietHours, String timeZone,
                          Instant snoozedUntil, List<Mute> mutes) {
}
