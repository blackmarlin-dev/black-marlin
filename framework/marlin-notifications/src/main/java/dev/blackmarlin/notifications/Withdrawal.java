package dev.blackmarlin.notifications;

import java.util.List;
import java.util.UUID;

/**
 * Notifications to clear from an account's devices: withdrawn by their key, or read elsewhere.
 *
 * @param account who they're for
 * @param key     the key withdrawn, or null
 * @param ids     the notifications read, or empty; with a null key, empty means all of them
 * @param unread  the account's unread count now, for the badge
 */
public record Withdrawal(String account, String key, List<UUID> ids, long unread) {

    public Withdrawal {
        ids = List.copyOf(ids);
    }
}
