package dev.blackmarlin.notifications;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What notifications were sent, per channel, without calling a provider (ADR 0101, N7). With
 * {@code marlin.notifications.record-only: true}, in the test profile, {@link Notifications}
 * stores each notification and sends it to this instead of push and email, right after the
 * transaction commits, so a test can look at once:
 *
 * <pre>{@code
 * var sent = notifications.recorded().sent(OrderShipped.class);
 * assertEquals(List.of(Channel.IN_APP, Channel.PUSH), sent.stream().map(Sent::channel).toList());
 * }</pre>
 *
 * <p>What's held for quiet hours, a snooze, a cap or a digest is in {@link #notSent()} until
 * {@code notifications.sendDue()} runs at a later clock.
 */
public final class TestNotifications {

    /**
     * A notification, or a digest, as one channel would have sent it.
     *
     * @param notification the record, or null for a digest
     * @param count        how many notifications with its key it stands for
     * @param unread       the badge the push carried
     * @param items        a digest's notifications, or empty
     */
    public record Sent(UUID id, Channel channel, String account, String type, String key, Content content, Notifiable notification,
                       int count, long unread, List<InboxItem> items) {

        /** Whether it's a digest. */
        public boolean digest() {
            return notification == null;
        }
    }

    /** A channel that didn't send a notification, and why: turned off, muted, held by quiet hours. */
    public record NotSent(UUID id, Channel channel, String account, String type, String reason) {
    }

    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private final List<NotSent> notSent = new CopyOnWriteArrayList<>();
    private final List<Withdrawal> withdrawn = new CopyOnWriteArrayList<>();

    /** Everything sent, in order. */
    public List<Sent> sent() {
        return List.copyOf(sent);
    }

    /** What was sent of one type, on every channel, in order. Digests aren't of one type. */
    public List<Sent> sent(Class<? extends Notifiable> type) {
        return sent.stream().filter(s -> type.isInstance(s.notification())).toList();
    }

    /** What was sent on one channel, in order. */
    public List<Sent> sent(Channel channel) {
        return sent.stream().filter(s -> s.channel() == channel).toList();
    }

    /** What was sent to one account, in order. */
    public List<Sent> sentTo(String account) {
        return sent.stream().filter(s -> s.account().equals(account)).toList();
    }

    /** The digests sent, in order. */
    public List<Sent> digests() {
        return sent.stream().filter(Sent::digest).toList();
    }

    /** What channels didn't send, with why. */
    public List<NotSent> notSent() {
        return List.copyOf(notSent);
    }

    /** What was cleared from accounts' devices: withdrawn by key, or read. */
    public List<Withdrawal> withdrawn() {
        return List.copyOf(withdrawn);
    }

    /** Forgets everything, between tests. */
    public void clear() {
        sent.clear();
        notSent.clear();
        withdrawn.clear();
    }

    void kept(UUID id, String account, NotificationType type, String key, Content content, Notifiable notification, int count,
              long unread) {
        sent.add(new Sent(id, Channel.IN_APP, account, type.type(), key, content, notification, count, unread, List.of()));
    }

    void notSent(UUID id, Channel channel, String account, String type, String reason) {
        notSent.add(new NotSent(id, channel, account, type, reason));
    }

    NotificationChannel channel(Channel channel) {
        return new NotificationChannel() {
            @Override
            public String send(Outgoing message) {
                sent.add(new Sent(message.id(), channel, message.account(), message.digest() ? null : message.type().type(),
                    message.key(), message.content(), message.notification(), message.count(), message.unread(), message.items()));
                return "recorded:" + message.id();
            }

            @Override
            public void withdraw(Withdrawal withdrawal) {
                if (channel == Channel.PUSH) {
                    withdrawn.add(withdrawal);
                }
            }
        };
    }
}
