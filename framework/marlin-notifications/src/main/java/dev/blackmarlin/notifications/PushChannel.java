package dev.blackmarlin.notifications;

import dev.blackmarlin.firebase.Push;
import dev.blackmarlin.firebase.PushMessage;
import dev.blackmarlin.firebase.PushResult;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Push through Firebase Cloud Messaging (ADR 0063) to each of the account's devices. Kept apart
 * from {@link Notifications} so apps without marlin-firebase never load it. The push's data has
 * {@code notificationId}, {@code type}, {@code link} and {@code badge}, the account's unread
 * count, so the app opens the right screen, shows the badge and reports receipts. A withdrawal is
 * a silent push whose data has {@code withdraw} (a key), {@code notificationIds}, or {@code all}.
 */
final class PushChannel implements NotificationChannel {

    private final Push push;
    private final Clock clock;

    PushChannel(Object push, Clock clock) {
        this.push = (Push) push;
        this.clock = clock;
    }

    @Override
    public String send(Outgoing message) {
        Content content = message.content();
        PushMessage.Builder builder = PushMessage.builder()
            .notification(content.title(), content.body())
            .data("badge", String.valueOf(message.unread()))
            .apns(Map.of("payload", Map.of("aps", Map.of("badge", message.unread()))));
        if (message.digest()) {
            builder.data("digest", message.items().stream().map(i -> i.id().toString()).collect(Collectors.joining(",")));
        } else {
            builder.data("notificationId", message.id().toString()).data("type", message.type().type());
        }
        if (message.count() > 1) {
            builder.data("count", String.valueOf(message.count()));
        }
        if (content.link() != null) {
            builder.data("link", content.link().toString());
        }
        if (content.image() != null) {
            builder.image(content.image().toString());
        }
        if (message.key() != null) {
            builder.collapseKey(message.key()).data("key", message.key());
        }
        Duration ttl = message.ttl(clock.instant());
        if (ttl != null) {
            builder.ttl(ttl.compareTo(Duration.ofDays(28)) > 0 ? Duration.ofDays(28) : ttl);
        }
        List<PushResult> results = push.sendToAccount(message.account(), builder.build());
        if (results.isEmpty()) {
            throw new Skipped("no device: the account has no push token");
        }
        String sent = null;
        PushResult.Failed failed = null;
        for (PushResult result : results) {
            switch (result) {
                case PushResult.Sent s -> sent = sent == null ? s.messageId() : sent;
                case PushResult.Failed f -> failed = f;
                case PushResult.Unregistered u -> { }
            }
        }
        if (sent != null) {
            return sent;
        }
        if (failed != null) {
            throw new Failed("FCM answered " + failed.status() + " " + failed.code() + ": " + failed.message(), failed.retryable(),
                failed.retryAfter(), null);
        }
        throw new Skipped("no device: every push token was gone");
    }

    @Override
    public void withdraw(Withdrawal withdrawal) {
        PushMessage.Builder builder = PushMessage.builder()
            .data("badge", String.valueOf(withdrawal.unread()))
            .apns(Map.of("headers", Map.of("apns-push-type", "background", "apns-priority", "5"),
                "payload", Map.of("aps", Map.of("content-available", 1, "badge", withdrawal.unread()))));
        if (withdrawal.key() != null) {
            builder.data("withdraw", withdrawal.key());
        } else if (!withdrawal.ids().isEmpty()) {
            builder.data("notificationIds", withdrawal.ids().stream().map(UUID::toString).collect(Collectors.joining(",")));
        } else {
            builder.data("all", "true");
        }
        push.sendToAccount(withdrawal.account(), builder.build());
    }
}
