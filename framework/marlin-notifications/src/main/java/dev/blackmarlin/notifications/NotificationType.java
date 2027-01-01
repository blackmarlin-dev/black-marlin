package dev.blackmarlin.notifications;

import java.util.List;

/**
 * A notification type, as the processor read it from {@link Notification}.
 *
 * @param javaType      the record
 * @param type          its name, such as {@code order.shipped}
 * @param description   what it's about, for the settings screen
 * @param channels      where it goes besides the inbox
 * @param frequencies   how often accounts may get it, the default first
 * @param required      whether accounts may not turn it off
 * @param urgent        whether quiet hours, snoozes and caps don't hold it
 * @param emailTemplate the email's template, or empty
 */
public record NotificationType(Class<? extends Notifiable> javaType, String type, String description,
                               List<Channel> channels, List<Frequency> frequencies, boolean required, boolean urgent,
                               String emailTemplate) {

    public NotificationType {
        channels = List.copyOf(channels);
        frequencies = frequencies.isEmpty() ? List.of(Frequency.INSTANT) : List.copyOf(frequencies);
    }

    /** The frequency an account gets unless it chooses another. */
    public Frequency defaultFrequency() {
        return frequencies.getFirst();
    }
}
