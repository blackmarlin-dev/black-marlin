package {{basePkg}}.notifications;

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Content;
import dev.blackmarlin.notifications.Notifiable;
import dev.blackmarlin.notifications.Notification;
import java.util.Locale;

/**
 * News for every account, such as a new feature or planned downtime. Add a record like this one
 * for each kind of notification the app sends: its type is what accounts turn on and off.
 */
@Notification(type = "announcement", description = "News and updates from us",
              channels = {{channels}})
public record Announcement(String title, String text, String link) implements Notifiable {

    @Override
    public Content content(Locale locale) {
        Content content = Content.of(title).body(text);
        return link == null ? content : content.link(link);
    }
}
