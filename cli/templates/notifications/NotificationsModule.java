package {{basePkg}}.notifications;

{{imports}}
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.EventChannels;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.notifications.Notifications;

/**
 * Notifications (ADR 0101): inject Notifications and call
 * notifications.notify(accountId, new Announcement(...)) with any @Notification record. Each is
 * kept in the account's inbox and sent on its type's channels after the transaction commits, as
 * the account's settings allow. NotificationsController serves the inbox, live updates and the
 * settings under /notifications. Added by `marlin add notifications`.
 */
@Module({{moduleImports}}controllers = NotificationsController.class, exports = Notifications.class)
public final class NotificationsModule {

    /** marlin.notifications.* sets the language and the queue; tests record instead of sending. */
    @Provides
    static Notifications notifications({{params}}) {
        return Notifications.builder(db).live(live).fromConfig(config){{calls}}
            .build();
    }
}
