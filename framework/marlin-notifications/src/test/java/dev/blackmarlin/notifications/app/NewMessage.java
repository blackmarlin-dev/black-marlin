package dev.blackmarlin.notifications.app;

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Content;
import dev.blackmarlin.notifications.Frequency;
import dev.blackmarlin.notifications.Notifiable;
import dev.blackmarlin.notifications.Notification;
import java.util.Locale;

/** A chat message: sent with the conversation as its key, so newer ones replace it. */
@Notification(type = "message.new", description = "Messages sent to you", channels = {Channel.PUSH, Channel.EMAIL},
              frequency = {Frequency.INSTANT, Frequency.HOURLY, Frequency.DAILY, Frequency.WEEKLY})
public record NewMessage(String from, String text) implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return Content.of(from).body(text);
    }

    @Override
    public Content content(Locale locale, int count) {
        return count == 1 ? content(locale) : Content.of(from + ": " + count + " new messages").body(text);
    }
}
