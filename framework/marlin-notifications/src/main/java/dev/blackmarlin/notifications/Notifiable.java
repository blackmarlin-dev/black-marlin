package dev.blackmarlin.notifications;

import java.util.Locale;

/** A notification's record: what it says, in the account's language. Annotate it with {@link Notification}. */
public interface Notifiable {

    /** What the notification says, in {@code locale}. */
    Content content(Locale locale);

    /**
     * What it says when it replaces {@code count - 1} unread notifications with the same key, such
     * as "Ada: 10 new messages". By default, {@link #content(Locale)}.
     */
    default Content content(Locale locale, int count) {
        return content(locale);
    }
}
