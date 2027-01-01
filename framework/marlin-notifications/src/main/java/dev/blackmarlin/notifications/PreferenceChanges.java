package dev.blackmarlin.notifications;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.util.List;

/**
 * Changes to an account's settings. What's left out stays as it is.
 *
 * @param channels   channels to turn on or off, or to change how often, per type
 * @param quietHours every channel's quiet hours, replacing the ones set before; empty for none
 * @param timeZone   the account's time zone, such as {@code Africa/Lagos}
 * @param caps       every channel's cap, replacing the ones set before; empty for none
 * @param digestAt   when daily and weekly digests go, such as {@code 18:00}
 * @param digestDay  the day weekly digests go, such as {@code FRIDAY}
 */
public record PreferenceChanges(List<ChannelChange> channels, List<QuietHours> quietHours, String timeZone, List<Cap> caps,
                                LocalTime digestAt, DayOfWeek digestDay) {

    /** Only channel changes, the rest left as they are. */
    public static PreferenceChanges channels(ChannelChange... changes) {
        return new PreferenceChanges(List.of(changes), null, null, null, null, null);
    }
}
