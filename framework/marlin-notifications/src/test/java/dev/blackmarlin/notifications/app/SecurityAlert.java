package dev.blackmarlin.notifications.app;

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Content;
import dev.blackmarlin.notifications.Notifiable;
import dev.blackmarlin.notifications.Notification;
import java.util.Locale;

@Notification(type = "security.sign-in", description = "A sign-in from a new device", channels = Channel.PUSH,
              required = true, urgent = true)
public record SecurityAlert(String device) implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return Content.of("New sign-in on " + device);
    }
}
