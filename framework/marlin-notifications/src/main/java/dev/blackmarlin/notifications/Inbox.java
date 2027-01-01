package dev.blackmarlin.notifications;

import java.util.List;

/**
 * A page of an account's inbox, newest first.
 *
 * @param items  the notifications
 * @param unread how many of the account's notifications are unread, the number for a badge
 * @param next   the cursor for the next, older page, or null on the last
 */
public record Inbox(List<InboxItem> items, long unread, String next) {
}
