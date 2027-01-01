package dev.blackmarlin.notifications;

import java.util.List;
import java.util.Locale;

/**
 * Notifications gathered into one message on one channel: what an account gets hourly, daily or
 * weekly, and what quiet hours, a snooze or a cap held. {@code Notifications.Builder.digests(...)}
 * says what it says; by default, the count as the title and each notification's title below.
 *
 * @param account who it's for
 * @param channel where it goes
 * @param locale  the account's language
 * @param items   the notifications, oldest first
 */
public record Digest(String account, Channel channel, Locale locale, List<InboxItem> items) {

    public Digest {
        items = List.copyOf(items);
    }

    /** The default: "3 new notifications", then each title, grouped by type. */
    static Content standard(Digest digest) {
        StringBuilder body = new StringBuilder();
        String type = null;
        for (InboxItem item : digest.items().stream()
                .sorted(java.util.Comparator.comparing(InboxItem::type)).toList()) {
            if (!item.type().equals(type) && type != null) {
                body.append('\n');
            }
            type = item.type();
            body.append("- ").append(item.title());
            if (item.link() != null && digest.channel() == Channel.EMAIL) {
                body.append("\n  ").append(item.link());
            }
            body.append('\n');
        }
        int n = digest.items().size();
        return Content.of(n + " new notification" + (n == 1 ? "" : "s")).body(body.toString().strip());
    }
}
