package dev.blackmarlin.notifications;

/** What a client reports about a notification it got, by push or live in the inbox (ADR 0101, N6). */
public enum Receipt {
    /** It reached the device, or the open app. */
    DELIVERED,
    /** The account tapped or opened it; the notification is read everywhere. */
    OPENED
}
