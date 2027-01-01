package dev.blackmarlin.notifications;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;

/**
 * An account's notification settings: every type the app has, with its channels, and the quiet
 * hours, snooze, mutes, caps and digest time that apply to all of them.
 *
 * @param types        each type and its channels
 * @param quietHours   the daily windows when a channel holds notifications
 * @param timeZone     the account's time zone for quiet hours and digests, such as {@code Africa/Lagos}
 * @param snoozedUntil when the account's snooze ends, or null
 * @param mutes        the keys muted
 * @param caps         the most a day on each capped channel
 * @param digestAt     when daily and weekly digests go, in the account's time zone
 * @param digestDay    the day weekly digests go
 */
public record Preferences(List<TypeSetting> types, List<QuietHours> quietHours, String timeZone,
                          Instant snoozedUntil, List<Mute> mutes, List<Cap> caps, LocalTime digestAt, DayOfWeek digestDay) {
}
