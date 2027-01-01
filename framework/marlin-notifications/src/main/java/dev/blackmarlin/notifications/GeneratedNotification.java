package dev.blackmarlin.notifications;

/**
 * Implemented by the {@code <Record>_Notification} class the processor generates for each
 * {@link Notification} record, and listed in {@code META-INF/services}, so
 * {@link Notifications} knows every type without reflection.
 */
public interface GeneratedNotification {

    /** The type. */
    NotificationType type();
}
