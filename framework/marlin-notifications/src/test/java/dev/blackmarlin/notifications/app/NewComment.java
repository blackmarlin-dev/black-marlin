package dev.blackmarlin.notifications.app;

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Content;
import dev.blackmarlin.notifications.Notifiable;
import dev.blackmarlin.notifications.Notification;
import java.util.Locale;

@Notification(type = "comment.new", description = "Comments on your posts", channels = Channel.PUSH)
public record NewComment(String post, String author) implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return Content.of(author + " commented on " + post);
    }
}
