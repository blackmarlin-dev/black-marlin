package dev.blackmarlin.notifications;

import dev.blackmarlin.validation.NotNull;
import java.time.LocalTime;

/**
 * A daily window, in the account's time zone, when a channel holds notifications until it ends,
 * such as push from 22:00 to 07:00. Urgent types still go.
 */
public record QuietHours(@NotNull Channel channel, @NotNull LocalTime from, @NotNull LocalTime to) {

    /** Whether {@code time} is inside the window, which may run past midnight. */
    public boolean covers(LocalTime time) {
        return from.isBefore(to)
            ? !time.isBefore(from) && time.isBefore(to)
            : !time.isBefore(from) || time.isBefore(to);
    }
}
