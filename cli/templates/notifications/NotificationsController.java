package {{pkg}};

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.EventStream;
import dev.blackmarlin.notifications.Inbox;
import dev.blackmarlin.notifications.Mute;
import dev.blackmarlin.notifications.Notifications;
import dev.blackmarlin.notifications.PreferenceChanges;
import dev.blackmarlin.notifications.Preferences;
import dev.blackmarlin.notifications.ReceiptReport;
import dev.blackmarlin.notifications.Snooze;
import dev.blackmarlin.notifications.Unread;
import java.util.UUID;

/**
 * The caller's notifications: the inbox, live over server-sent events, and the settings screen.
 * Every route works on the caller's own notifications only. Added by
 * `marlin add notifications`.
 */
@Authenticated
@Controller("/notifications")
public class NotificationsController {

    private final Notifications notifications;

    public NotificationsController(Notifications notifications) {
        this.notifications = notifications;
    }

    /** The caller's inbox, newest first; {@code before} is the page before's next cursor. */
    @Get
    public Inbox inbox(@CurrentUser Principal caller, @Query String before, @Query Integer limit) {
        return notifications.inbox(caller.subject(), before, limit == null ? 0 : limit);
    }

    /** How many of the caller's notifications are unread. */
    @Get("/unread")
    public Unread unread(@CurrentUser Principal caller) {
        return new Unread(notifications.unread(caller.subject()));
    }

    /** notification.new and notification.read as they happen, each with the unread count. */
    @Get("/live")
    public void live(@CurrentUser Principal caller, EventStream stream) {
        notifications.live(caller.subject(), stream);
    }

    @Post("/{id}/read")
    @Status(204)
    public void read(@CurrentUser Principal caller, @Param UUID id) {
        notifications.read(caller.subject(), id);
    }

    @Post("/read-all")
    public Unread readAll(@CurrentUser Principal caller) {
        notifications.readAll(caller.subject());
        return new Unread(0);
    }

    /** A push, or the live inbox, brought a notification to the caller, or the caller opened it. */
    @Post("/{id}/events")
    @Status(204)
    public void report(@CurrentUser Principal caller, @Param UUID id, @Body ReceiptReport report) {
        notifications.report(caller.subject(), id, report.receipt(), report.channelOrPush());
    }

    /** Every notification type with its channels, and the quiet hours, snooze and mutes. */
    @Get("/preferences")
    public Preferences preferences(@CurrentUser Principal caller) {
        return notifications.preferences(caller.subject());
    }

    @Put("/preferences")
    public Preferences update(@CurrentUser Principal caller, @Body PreferenceChanges changes) {
        return notifications.update(caller.subject(), changes);
    }

    @Put("/snooze")
    public Preferences snooze(@CurrentUser Principal caller, @Body Snooze snooze) {
        return notifications.snooze(caller.subject(), snooze);
    }

    @Delete("/snooze")
    public Preferences unsnooze(@CurrentUser Principal caller) {
        return notifications.unsnooze(caller.subject());
    }

    /** Mutes one key, such as a conversation, until a time or for good. */
    @Put("/mutes")
    public Preferences mute(@CurrentUser Principal caller, @Body Mute mute) {
        return notifications.mute(caller.subject(), mute);
    }

    @Delete("/mutes/{key}")
    public Preferences unmute(@CurrentUser Principal caller, @Param String key) {
        return notifications.unmute(caller.subject(), key);
    }
}
