package dev.blackmarlin.notifications;

import java.util.List;

/**
 * A notification type, as the processor read it from {@link Notification}.
 *
 * @param javaType      the record
 * @param type          its name, such as {@code order.shipped}
 * @param description   what it's about, for the settings screen
 * @param channels      where it goes besides the inbox
 * @param required      whether accounts may not turn it off
 * @param urgent        whether quiet hours and snoozes don't hold it
 * @param emailTemplate the email's template, or empty
 */
public record NotificationType(Class<? extends Notifiable> javaType, String type, String description,
                               List<Channel> channels, boolean required, boolean urgent, String emailTemplate) {

    public NotificationType {
        channels = List.copyOf(channels);
    }
}
