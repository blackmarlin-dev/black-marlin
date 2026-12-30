package dev.blackmarlin.firebase;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A push message for Firebase Cloud Messaging: who it goes to, what it shows, and how long it may
 * wait for an offline device.
 *
 * <pre>{@code
 * PushMessage message = PushMessage.builder()
 *     .notification("Order shipped", "Your order 1042 is on its way")
 *     .data("orderId", "1042")
 *     .ttl(Duration.ofHours(4))
 *     .collapseKey("order-1042")
 *     .build();
 * push.sendToAccount(accountId, message);
 * }</pre>
 *
 * <p>The target is one of a token, a topic or a condition; {@link Push#sendToAccount} fills in
 * each of the account's tokens. {@code ttl}, {@code collapseKey} and {@code highPriority} are
 * written for Android, APNs and web push alike, and {@code android}, {@code apns} and
 * {@code webpush} add or replace fields in FCM's own format.
 *
 * @param ttlSeconds how long FCM keeps the message for an offline device, or null for its default
 *                   (four weeks)
 */
public record PushMessage(String token, String topic, String condition, String title, String body, String image,
                          Map<String, String> data, Long ttlSeconds, String collapseKey, boolean highPriority,
                          Map<String, Object> android, Map<String, Object> apns, Map<String, Object> webpush) {

    public PushMessage {
        data = data == null ? Map.of() : Map.copyOf(data);
        android = android == null ? Map.of() : Map.copyOf(android);
        apns = apns == null ? Map.of() : Map.copyOf(apns);
        webpush = webpush == null ? Map.of() : Map.copyOf(webpush);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** This message, sent to one device token. */
    public PushMessage toToken(String token) {
        return new PushMessage(token, null, null, title, body, image, data, ttlSeconds, collapseKey, highPriority, android,
            apns, webpush);
    }

    /** Who it goes to, for messages and the Dev UI: the token's last characters, the topic or the condition. */
    String target() {
        if (token != null) {
            return "token …" + token.substring(Math.max(0, token.length() - 6));
        }
        return topic != null ? "topic " + topic : condition != null ? "condition " + condition : "nobody";
    }

    /** The request body for FCM's {@code messages:send}. */
    Map<String, Object> fcm(Instant now) {
        Map<String, Object> message = new LinkedHashMap<>();
        if (token != null) {
            message.put("token", token);
        } else if (topic != null) {
            message.put("topic", topic);
        } else {
            message.put("condition", condition);
        }
        if (title != null || body != null || image != null) {
            Map<String, Object> notification = new LinkedHashMap<>();
            put(notification, "title", title);
            put(notification, "body", body);
            put(notification, "image", image);
            message.put("notification", notification);
        }
        if (!data.isEmpty()) {
            message.put("data", data);
        }
        Map<String, Object> androidPart = new LinkedHashMap<>();
        Map<String, Object> apnsHeaders = new LinkedHashMap<>();
        Map<String, Object> webHeaders = new LinkedHashMap<>();
        if (ttlSeconds != null) {
            androidPart.put("ttl", ttlSeconds + "s");
            apnsHeaders.put("apns-expiration", String.valueOf(now.getEpochSecond() + ttlSeconds));
            webHeaders.put("TTL", String.valueOf(ttlSeconds));
        }
        if (collapseKey != null) {
            androidPart.put("collapse_key", collapseKey);
            apnsHeaders.put("apns-collapse-id", collapseKey);
            webHeaders.put("Topic", collapseKey);
        }
        if (highPriority) {
            androidPart.put("priority", "high");
            apnsHeaders.put("apns-priority", "10");
            webHeaders.put("Urgency", "high");
        }
        putMerged(message, "android", androidPart, android);
        putMerged(message, "apns", apnsHeaders.isEmpty() ? Map.of() : Map.of("headers", apnsHeaders), apns);
        putMerged(message, "webpush", webHeaders.isEmpty() ? Map.of() : Map.of("headers", webHeaders), webpush);
        return Map.of("message", message);
    }

    private static void put(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static void putMerged(Map<String, Object> message, String key, Map<String, Object> ours, Map<String, Object> theirs) {
        Map<String, Object> merged = merge(ours, theirs);
        if (!merged.isEmpty()) {
            message.put(key, merged);
        }
    }

    /** {@code ours} with {@code theirs} on top; nested objects are merged too. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> merge(Map<String, Object> ours, Map<String, Object> theirs) {
        Map<String, Object> merged = new LinkedHashMap<>(ours);
        theirs.forEach((key, value) -> merged.merge(key, value, (a, b) -> a instanceof Map<?, ?> am && b instanceof Map<?, ?> bm
            ? merge((Map<String, Object>) am, (Map<String, Object>) bm) : b));
        return merged;
    }

    public static final class Builder {
        private String token;
        private String topic;
        private String condition;
        private String title;
        private String body;
        private String image;
        private final Map<String, String> data = new LinkedHashMap<>();
        private Long ttlSeconds;
        private String collapseKey;
        private boolean highPriority;
        private Map<String, Object> android = Map.of();
        private Map<String, Object> apns = Map.of();
        private Map<String, Object> webpush = Map.of();

        private Builder() {
        }

        /** Send to one device: a registration token from the client SDK's {@code getToken()}. */
        public Builder token(String token) {
            this.token = token;
            return this;
        }

        /** Send to every device subscribed to this topic, such as {@code news}. */
        public Builder topic(String topic) {
            this.topic = topic;
            return this;
        }

        /** Send to devices whose topics match, such as {@code 'news' in topics && 'ng' in topics}. */
        public Builder condition(String condition) {
            this.condition = condition;
            return this;
        }

        /** What the device shows, when the app isn't open. */
        public Builder notification(String title, String body) {
            this.title = title;
            this.body = body;
            return this;
        }

        /** An image shown with the notification, by its https address. */
        public Builder image(String url) {
            this.image = url;
            return this;
        }

        /** A key and value the app receives; FCM carries strings only. */
        public Builder data(String key, String value) {
            this.data.put(key, value);
            return this;
        }

        /** How long FCM keeps the message for a device that's offline; 0 delivers now or never. */
        public Builder ttl(Duration ttl) {
            this.ttlSeconds = ttl.toSeconds();
            return this;
        }

        /** Messages with the same key replace each other on a device that hasn't shown them yet. */
        public Builder collapseKey(String key) {
            this.collapseKey = key;
            return this;
        }

        /** Wake the device now, for messages the user is waiting for, such as a chat message. */
        public Builder highPriority() {
            this.highPriority = true;
            return this;
        }

        /** Fields of FCM's {@code android} object, added or replacing those this builder writes. */
        public Builder android(Map<String, Object> fields) {
            this.android = fields;
            return this;
        }

        /** Fields of FCM's {@code apns} object, such as {@code payload.aps.sound}. */
        public Builder apns(Map<String, Object> fields) {
            this.apns = fields;
            return this;
        }

        /** Fields of FCM's {@code webpush} object, such as {@code fcm_options.link}. */
        public Builder webpush(Map<String, Object> fields) {
            this.webpush = fields;
            return this;
        }

        public PushMessage build() {
            long targets = java.util.stream.Stream.of(token, topic, condition).filter(t -> t != null).count();
            if (targets > 1) {
                throw new IllegalStateException("A push message goes to one of a token, a topic or a condition, not "
                    + targets + " of them. Send it once for each.");
            }
            if (ttlSeconds != null && (ttlSeconds < 0 || ttlSeconds > 2_419_200)) {
                throw new IllegalStateException("A push message's ttl is between 0 and 28 days, FCM's limit.");
            }
            return new PushMessage(token, topic, condition, title, body, image, data, ttlSeconds, collapseKey, highPriority,
                android, apns, webpush);
        }
    }
}
