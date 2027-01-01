package {{pkg}};

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Content;
import dev.blackmarlin.notifications.Notifiable;
import dev.blackmarlin.notifications.Notification;
import java.util.Locale;
import java.util.UUID;

/**
 * A new message for a member who isn't connected. A conversation's unread messages collapse into
 * one, so content(locale, count) says how many. ChatNotices sends it.
 *
 * @param conversation the conversation, which the notification opens
 * @param seq          the message's number in the conversation
 * @param sender       the sender's name
 * @param title        the group's title, or null for a direct conversation
 * @param text         the message's text, or what files it has
 */
@Notification(type = "chat.message", description = "New messages in your conversations",
              channels = {{channels}})
public record ChatMessageNotice(UUID conversation, long seq, String sender, String title, String text)
    implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return content(locale, 1);
    }

    @Override
    public Content content(Locale locale, int count) {
        String heading = title == null ? sender : sender + " in " + title;
        return Content.of(heading)
            .body(count == 1 ? text : count + " new messages")
            .link("/chat/" + conversation);
    }
}
