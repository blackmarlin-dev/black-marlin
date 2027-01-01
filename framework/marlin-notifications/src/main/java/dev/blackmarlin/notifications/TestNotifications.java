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
 */
public final class TestNotifications {

    /** A notification as one channel would have sent it. */
    public record Sent(UUID id, Channel channel, String account, String type, String key, Content content, Notifiable notification) {
    }

    /** A channel that didn't send a notification, and why: turned off, muted, held by quiet hours. */
    public record NotSent(UUID id, Channel channel, String account, String type, String reason) {
    }

    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private final List<NotSent> notSent = new CopyOnWriteArrayList<>();

    /** Everything sent, in order. */
    public List<Sent> sent() {
        return List.copyOf(sent);
    }

    /** What was sent of one type, on every channel, in order. */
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

    /** What channels didn't send, with why. */
    public List<NotSent> notSent() {
        return List.copyOf(notSent);
    }

    /** Forgets everything, between tests. */
    public void clear() {
        sent.clear();
        notSent.clear();
    }

    void kept(UUID id, String account, NotificationType type, String key, Content content, Notifiable notification) {
        sent.add(new Sent(id, Channel.IN_APP, account, type.type(), key, content, notification));
    }

    void notSent(UUID id, Channel channel, String account, String type, String reason) {
        notSent.add(new NotSent(id, channel, account, type, reason));
    }

    NotificationChannel channel(Channel channel) {
        return message -> {
            sent.add(new Sent(message.id(), channel, message.account(), message.type().type(), message.key(), message.content(),
                message.notification()));
            return "recorded";
        };
    }
}
