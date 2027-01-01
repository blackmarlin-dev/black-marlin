package {{pkg}};

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Content;
import dev.blackmarlin.notifications.Notifiable;
import dev.blackmarlin.notifications.Notification;
import java.util.Locale;
import java.util.UUID;

/**
 * A group message that names a member who isn't connected. It has a key of its own, so it
 * arrives when the member has muted the conversation. ChatNotices sends it.
 *
 * @param conversation the group, which the notification opens
 * @param seq          the message's number in the group
 * @param sender       the sender's name
 * @param title        the group's title
 * @param text         the message's text, or what files it has
 */
@Notification(type = "chat.mention", description = "When someone mentions you in a group",
              channels = {{channels}})
public record ChatMention(UUID conversation, long seq, String sender, String title, String text)
    implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return content(locale, 1);
    }

    @Override
    public Content content(Locale locale, int count) {
        return Content.of(sender + " mentioned you in " + title)
            .body(count == 1 ? text : count + " mentions")
            .link("/chat/" + conversation);
    }
}
