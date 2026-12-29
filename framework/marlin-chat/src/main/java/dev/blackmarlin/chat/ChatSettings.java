package dev.blackmarlin.chat;

/**
 * An account's chat settings.
 *
 * @param showReadReceipts false hides this account's reads from others; it then doesn't see others'
 *     either. Its reads still clear its own unread counts
 */
public record ChatSettings(boolean showReadReceipts) {
}
