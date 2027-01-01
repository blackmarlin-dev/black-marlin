package dev.blackmarlin.notifications;

/** What a client reports about a push it got (ADR 0101, N6). */
public enum Receipt {
    /** The push reached the device. */
    DELIVERED,
    /** The account tapped it; the notification is read everywhere. */
    OPENED
}
