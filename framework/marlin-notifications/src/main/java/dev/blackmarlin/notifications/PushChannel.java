package dev.blackmarlin.notifications;

import dev.blackmarlin.firebase.Push;
import dev.blackmarlin.firebase.PushMessage;
import dev.blackmarlin.firebase.PushResult;
import java.util.List;

/**
 * Push through Firebase Cloud Messaging (ADR 0063) to each of the account's devices. Kept apart
 * from {@link Notifications} so apps without marlin-firebase never load it. The push's data has
 * {@code notificationId}, {@code type} and {@code link}, so the app opens the right screen and
 * reports receipts.
 */
final class PushChannel implements NotificationChannel {

    private final Push push;

    PushChannel(Object push) {
        this.push = (Push) push;
    }

    @Override
    public String send(Outgoing message) {
        Content content = message.content();
        PushMessage.Builder builder = PushMessage.builder()
            .notification(content.title(), content.body())
            .data("notificationId", message.id().toString())
            .data("type", message.type().type());
        if (content.link() != null) {
            builder.data("link", content.link().toString());
        }
        if (content.image() != null) {
            builder.image(content.image().toString());
        }
        if (message.key() != null) {
            builder.collapseKey(message.key()).data("key", message.key());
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
                null);
        }
        throw new Skipped("no device: every push token was gone");
    }
}
