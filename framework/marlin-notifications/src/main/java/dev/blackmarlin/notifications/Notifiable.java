package dev.blackmarlin.notifications;

import java.util.Locale;

/** A notification's record: what it says, in the account's language. Annotate it with {@link Notification}. */
public interface Notifiable {

    /** What the notification says, in {@code locale}. */
    Content content(Locale locale);
}
