package dev.blackmarlin.notifications;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.EventChannels;
import dev.blackmarlin.core.http.EventStream;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Ids;
import dev.blackmarlin.notifications.NotificationStore.Settings;
import dev.blackmarlin.notifications.NotificationStore.Stored;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Notifications (ADR 0101): one call sends a notification to the account's inbox and to each
 * channel the account has on for its type.
 *
 * <pre>{@code
 * notifications.notify(order.customer(), new OrderShipped(order.number(), "DHL", tracking));
 * }</pre>
 *
 * <p>{@code notify} stores the notification in the caller's transaction and returns. Each channel
 * is sent after the commit, on the queue when the builder has one, so a rolled-back order sends
 * nothing and a slow provider never holds up a request. When it's sent, the account's settings
 * decide: a channel turned off for the type or a muted key skips it, and quiet hours or a snooze
 * hold it until they end, unless the type is urgent.
 *
 * <p>The inbox keeps every notification. An account's open apps get {@code notification.new} and
 * {@code notification.read} on the server-sent events stream {@link #live} subscribes, with the
 * unread count for a badge.
 */
public final class Notifications {

    /** The server-sent events channel of an account's inbox: {@code notifications:<account>}. */
    public static final String LIVE = "notifications:";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.notifications");
    private static final int PAGE = 20;
    private static final int PAGE_MAX = 100;
    private static final Duration SNOOZE_MAX = Duration.ofDays(30);
    private static final List<String> BEFORE_DELIVERED = List.of("SENT");
    private static final List<String> BEFORE_READ = List.of("SENT", "DELIVERED");

    private final Db db;
    private final NotificationStore store;
    private final Clock clock;
    private final Map<Class<?>, NotificationType> byClass = new HashMap<>();
    private final Map<String, NotificationType> byName = new LinkedHashMap<>();
    private final Map<Channel, NotificationChannel> channels = new EnumMap<>(Channel.class);
    private final Function<String, Locale> locales;
    private final EventChannels live;
    private final TestNotifications recorded;
    private final NotificationQueue queue;
    private volatile ScheduledExecutorService later;

    private Notifications(Builder builder) {
        this.db = builder.db;
        this.store = new NotificationStore(builder.db);
        this.clock = builder.clock;
        this.locales = builder.locales;
        this.live = builder.live;
        this.recorded = builder.recordOnly ? new TestNotifications() : null;
        List<NotificationType> types = builder.types != null ? builder.types : discovered();
        for (NotificationType type : types) {
            NotificationType before = byName.putIfAbsent(type.type(), type);
            if (before != null && before.javaType() != type.javaType()) {
                throw new IllegalStateException("Two notification types are named " + type.type() + ": "
                    + before.javaType().getName() + " and " + type.javaType().getName()
                    + ". Give one of them another @Notification(type = ...).");
            }
            byClass.put(type.javaType(), type);
        }
        if (recorded != null) {
            channels.put(Channel.PUSH, recorded.channel(Channel.PUSH));
            channels.put(Channel.EMAIL, recorded.channel(Channel.EMAIL));
        } else {
            if (builder.push != null) {
                channels.put(Channel.PUSH, new PushChannel(builder.push));
            }
            if (builder.mailer != null) {
                channels.put(Channel.EMAIL, new EmailChannel(builder.mailer, builder.emails));
            }
            channels.putAll(builder.channels);
            for (NotificationType type : byName.values()) {
                for (Channel channel : type.channels()) {
                    if (channel != Channel.IN_APP && !channels.containsKey(channel)) {
                        LOG.log(System.Logger.Level.WARNING, "Notification type " + type.type() + " goes to " + channel
                            + ", which isn't set up, so it's skipped there. " + setUp(channel));
                    }
                }
            }
        }
        this.queue = builder.queues != null && recorded == null
            ? new NotificationQueue(builder.queues, builder.queueName, this) : null;
    }

    /** Notifications on {@code db}'s tables, with the types the processor found. */
    public static Builder builder(Db db) {
        return new Builder(db);
    }

    private static List<NotificationType> discovered() {
        List<NotificationType> types = new ArrayList<>();
        for (GeneratedNotification generated : ServiceLoader.load(GeneratedNotification.class, Notifications.class.getClassLoader())) {
            types.add(generated.type());
        }
        return types;
    }

    private static String setUp(Channel channel) {
        return switch (channel) {
            case PUSH -> "Run `marlin add firebase`, then build Notifications with .push(push).";
            case EMAIL -> "Run `marlin add mail`, then build Notifications with .mailer(mailer) and .emails(...).";
            case IN_APP -> "";
        };
    }

    // Sending

    /** Sends {@code notification} to {@code account} with its type's defaults, and returns its id. */
    public UUID notify(String account, Notifiable notification) {
        return notify(account, notification, Delivery.defaults());
    }

    /**
     * Stores {@code notification} in {@code account}'s inbox, in the caller's transaction, and
     * sends it on each of its type's channels after the commit.
     *
     * @return the notification's id
     * @throws IllegalArgumentException when the record isn't a {@link Notification} type
     */
    public UUID notify(String account, Notifiable notification, Delivery delivery) {
        Objects.requireNonNull(account, "notify needs the account to send to");
        Objects.requireNonNull(notification, "notify needs a notification");
        NotificationType type = typeOf(notification);
        Content content = Objects.requireNonNull(notification.content(locales.apply(account)),
            () -> notification.getClass().getSimpleName() + ".content(...) returned null; return Content.of(\"...\").");
        UUID id = Ids.uuidV7();
        String key = delivery == null ? null : delivery.key();
        db.inTransaction(() -> {
            store.insert(new Stored(id, account, type.type(), key, content, null, clock.instant(), null), notification);
            db.afterCommit(() -> {
                if (recorded != null) {
                    recorded.kept(id, account, type, key, content, notification);
                }
                publish(account, "notification.new", Map.of("item", item(new Stored(id, account, type.type(), key, content,
                    Json.write(notification), clock.instant(), null)), "unread", store.unread(account)));
            });
            for (Channel channel : type.channels()) {
                if (channel == Channel.IN_APP) {
                    continue;
                }
                if (queue != null) {
                    queue.add(id, channel, null);
                } else {
                    db.afterCommit(() -> later(id, channel, null));
                }
            }
            return null;
        });
        return id;
    }

    /** The type of {@code notification}'s record. */
    public NotificationType typeOf(Notifiable notification) {
        NotificationType type = byClass.get(notification.getClass());
        if (type == null) {
            throw new IllegalArgumentException(notification.getClass().getName() + " isn't a notification type. Annotate it with"
                + " @Notification(type = \"...\") and build with marlin-processor, which registers it.");
        }
        return type;
    }

    /** Every notification type in the app, by name. */
    public List<NotificationType> types() {
        return List.copyOf(byName.values());
    }

    /**
     * Sends one stored notification on one channel, as the account's settings allow. The queue's
     * worker calls it; a retryable failure is thrown, so the queue tries again.
     */
    void deliver(UUID id, Channel channel) {
        Stored n = store.find(id).orElse(null);
        if (n == null) {
            return;
        }
        UUID delivery = UUID.nameUUIDFromBytes((id + ":" + channel).getBytes(StandardCharsets.UTF_8));
        Instant now = clock.instant();
        NotificationType type = byName.get(n.type());
        String skip = type == null ? "the app no longer has type " + n.type()
            : !enabled(n.account(), type, channel, null) ? "turned off for " + type.type()
            : n.key() != null && !type.required() && store.muted(n.account(), n.key(), now) ? "muted: " + n.key()
            : n.readAt() != null ? "read already"
            : !channels.containsKey(channel) ? channel + " isn't set up. " + setUp(channel)
            : null;
        if (skip != null) {
            record(delivery, n, channel, "SKIPPED", skip, null, now);
            return;
        }
        if (!type.urgent()) {
            Hold hold = held(n.account(), channel, now);
            if (hold != null) {
                record(delivery, n, channel, "QUEUED", hold.reason(), null, now);
                if (queue != null) {
                    queue.add(id, channel, hold.until());
                } else {
                    later(id, channel, hold.until());
                }
                return;
            }
        }
        try {
            String providerId = channels.get(channel).send(new NotificationChannel.Outgoing(id, n.account(), type, n.key(),
                n.content(), n.data()));
            record(delivery, n, channel, "SENT", null, providerId, clock.instant());
        } catch (NotificationChannel.Skipped e) {
            record(delivery, n, channel, "SKIPPED", e.getMessage(), null, clock.instant());
        } catch (NotificationChannel.Failed e) {
            record(delivery, n, channel, "FAILED", e.getMessage(), null, clock.instant());
            throw e;
        } catch (RuntimeException e) {
            record(delivery, n, channel, "FAILED", String.valueOf(e.getMessage()), null, clock.instant());
            throw new NotificationChannel.Failed(String.valueOf(e.getMessage()), true, e);
        }
    }

    private void record(UUID delivery, Stored n, Channel channel, String status, String reason, String providerId, Instant at) {
        String shortReason = reason == null || reason.length() <= 500 ? reason : reason.substring(0, 497) + "...";
        store.delivery(delivery, n.id(), channel, status, shortReason, providerId, at);
        if (recorded != null && !status.equals("SENT")) {
            recorded.notSent(n.id(), channel, n.account(), n.type(), status.equals("QUEUED") ? "held: " + reason : reason);
        }
    }

    /** Without a queue: at once after the commit on a virtual thread, or later; in tests, at once on this thread. */
    private void later(UUID id, Channel channel, Instant at) {
        Runnable send = () -> {
            try {
                deliver(id, channel);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't send notification " + id + " on " + channel + ": " + e.getMessage()
                    + ". Add marlin-queue (`marlin add queue`) and build Notifications with .queues(queues) to retry.");
            }
        };
        if (at == null && recorded != null) {
            send.run();
        } else if (at == null) {
            Thread.ofVirtual().name("marlin-notifications").start(send);
        } else {
            scheduler().schedule(send, Math.max(0, Duration.between(clock.instant(), at).toMillis()), TimeUnit.MILLISECONDS);
        }
    }

    private ScheduledExecutorService scheduler() {
        ScheduledExecutorService s = later;
        if (s == null) {
            synchronized (this) {
                if (later == null) {
                    later = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("marlin-notifications-later").factory());
                }
                s = later;
            }
        }
        return s;
    }

    /** Why and until when a channel holds the account's notifications now, or null. */
    private record Hold(Instant until, String reason) {
    }

    private Hold held(String account, Channel channel, Instant now) {
        Settings settings = store.settings(account);
        if (settings.snoozedUntil() != null && settings.snoozedUntil().isAfter(now)) {
            return new Hold(settings.snoozedUntil(), "snoozed until " + settings.snoozedUntil());
        }
        ZoneId zone = zone(settings.timeZone());
        ZonedDateTime local = now.atZone(zone);
        for (QuietHours hours : store.quietHours(account)) {
            if (hours.channel() == channel && hours.covers(local.toLocalTime())) {
                ZonedDateTime end = local.with(hours.to());
                if (!end.isAfter(local)) {
                    end = end.plusDays(1);
                }
                return new Hold(end.toInstant(), "quiet hours until " + hours.to());
            }
        }
        return null;
    }

    private static ZoneId zone(String name) {
        try {
            return name == null ? ZoneOffset.UTC : ZoneId.of(name);
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }

    /** Whether {@code channel} is on for the account and type: the account's choice, else the type's channels. */
    private boolean enabled(String account, NotificationType type, Channel channel, Map<String, Boolean> chosen) {
        if (!type.channels().contains(channel)) {
            return false;
        }
        if (type.required() || channel == Channel.IN_APP) {
            return true;
        }
        if (chosen != null) {
            return chosen.getOrDefault(type.type() + "/" + channel, true);
        }
        return store.channelSettings(account, type.type()).stream().filter(s -> s.channel() == channel).findFirst()
            .map(ChannelSetting::on).orElse(true);
    }

    // The inbox

    /** The newest page of {@code account}'s inbox. */
    public Inbox inbox(String account) {
        return inbox(account, null, PAGE);
    }

    /**
     * A page of {@code account}'s inbox, newest first.
     *
     * @param before the {@code next} cursor of the page before, or null for the newest
     * @param limit  how many, up to 100
     */
    public Inbox inbox(String account, String before, int limit) {
        int size = Math.clamp(limit <= 0 ? PAGE : limit, 1, PAGE_MAX);
        Instant beforeAt = null;
        UUID beforeId = null;
        if (before != null && !before.isBlank()) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(before), StandardCharsets.UTF_8).split("\\|", 2);
                beforeAt = Instant.parse(parts[0]);
                beforeId = UUID.fromString(parts[1]);
            } catch (RuntimeException e) {
                throw HttpStatusException.badRequest("The inbox cursor \"" + before + "\" isn't one this app gave. Send the next value"
                    + " of the page before, or leave it out for the newest page.");
            }
        }
        List<Stored> rows = store.page(account, beforeAt, beforeId, size + 1);
        String next = null;
        if (rows.size() > size) {
            rows = rows.subList(0, size);
            Stored last = rows.getLast();
            next = Base64.getUrlEncoder().withoutPadding().encodeToString((last.createdAt() + "|" + last.id())
                .getBytes(StandardCharsets.UTF_8));
        }
        return new Inbox(rows.stream().map(Notifications::item).toList(), store.unread(account), next);
    }

    /** How many of {@code account}'s notifications are unread: the number for a badge. */
    public long unread(String account) {
        return store.unread(account);
    }

    /** Marks one of {@code account}'s notifications read, and tells its open apps. */
    public void read(String account, UUID id) {
        owned(account, id);
        if (store.read(account, id, clock.instant())) {
            db.afterCommit(() -> publish(account, "notification.read", readEvent(id, account)));
        }
    }

    /** Marks all of {@code account}'s notifications read, and returns how many were unread. */
    public int readAll(String account) {
        int count = store.readAll(account, clock.instant());
        if (count > 0) {
            db.afterCommit(() -> publish(account, "notification.read", readEvent(null, account)));
        }
        return count;
    }

    /**
     * Records what a client reports about a push: delivered to the device, or opened, which also
     * marks the notification read.
     */
    public void report(String account, UUID id, Receipt receipt) {
        owned(account, id);
        Instant now = clock.instant();
        switch (receipt) {
            case DELIVERED -> store.receipt(id, Channel.PUSH, "DELIVERED", BEFORE_DELIVERED, now);
            case OPENED -> {
                store.receipt(id, Channel.PUSH, "READ", BEFORE_READ, now);
                read(account, id);
            }
        }
    }

    /** How far a notification got on each channel, oldest first. */
    public List<DeliveryStatus> deliveries(UUID id) {
        return store.deliveries(id);
    }

    /**
     * Subscribes {@code stream} to {@code account}'s inbox: {@code notification.new} and
     * {@code notification.read}, each with the unread count. Sends {@code notification.unread} first.
     */
    public void live(String account, EventStream stream) {
        stream.subscribe(LIVE + account);
        stream.send("notification.unread", Map.of("unread", store.unread(account)));
    }

    private void owned(String account, UUID id) {
        if (store.find(account, id).isEmpty()) {
            throw HttpStatusException.notFound("No notification " + id + " in this account's inbox.");
        }
    }

    private Map<String, Object> readEvent(UUID id, String account) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", id);
        event.put("unread", store.unread(account));
        return event;
    }

    private void publish(String account, String name, Object data) {
        if (live != null) {
            live.publish(LIVE + account, name, data);
        }
    }

    private static InboxItem item(Stored n) {
        Content c = n.content();
        return new InboxItem(n.id(), n.type(), n.key(), c.title(), c.body(), c.link() == null ? null : c.link().toString(),
            c.image() == null ? null : c.image().toString(), n.data() == null ? null : Json.parse(n.data()), n.createdAt(),
            n.readAt());
    }

    // Settings

    /** {@code account}'s settings: every type with its channels, quiet hours, snooze and mutes. */
    public Preferences preferences(String account) {
        Map<String, Boolean> chosen = new HashMap<>();
        for (Object[] row : store.allChannelSettings(account)) {
            chosen.put(row[0] + "/" + row[1], (Boolean) row[2]);
        }
        List<TypeSetting> types = byName.values().stream()
            .sorted(Comparator.comparing(NotificationType::type))
            .map(type -> new TypeSetting(type.type(), type.description(), type.required(), type.urgent(),
                type.channels().stream().filter(c -> c != Channel.IN_APP)
                    .map(c -> new ChannelSetting(c, enabled(account, type, c, chosen))).toList()))
            .toList();
        Settings settings = store.settings(account);
        Instant now = clock.instant();
        Instant snoozed = settings.snoozedUntil() != null && settings.snoozedUntil().isAfter(now) ? settings.snoozedUntil() : null;
        return new Preferences(types, store.quietHours(account), settings.timeZone() == null ? "UTC" : settings.timeZone(), snoozed,
            store.mutes(account, now));
    }

    /** Changes {@code account}'s settings, and returns them. What {@code changes} leaves out stays. */
    public Preferences update(String account, PreferenceChanges changes) {
        db.inTransaction(() -> {
            if (changes.timeZone() != null) {
                try {
                    store.timeZone(account, ZoneId.of(changes.timeZone()).getId());
                } catch (DateTimeException e) {
                    throw HttpStatusException.badRequest("\"" + changes.timeZone() + "\" isn't a time zone. Use a name such as"
                        + " Africa/Lagos or Europe/London.");
                }
            }
            for (ChannelChange change : changes.channels() == null ? List.<ChannelChange>of() : changes.channels()) {
                NotificationType type = byName.get(change.type());
                if (type == null) {
                    throw HttpStatusException.badRequest("There's no notification type " + change.type() + ". The app's types are: "
                        + String.join(", ", byName.keySet()) + ".");
                }
                if (change.channel() == Channel.IN_APP || !type.channels().contains(change.channel())) {
                    throw HttpStatusException.badRequest(type.type() + " isn't sent by " + change.channel() + ". Its channels are: "
                        + type.channels().stream().filter(c -> c != Channel.IN_APP).map(Enum::name).toList() + ".");
                }
                if (type.required() && !change.on()) {
                    throw HttpStatusException.badRequest(type.type() + " can't be turned off: the app needs every account to get it.");
                }
                store.channelSetting(account, type.type(), change.channel(), change.on());
            }
            if (changes.quietHours() != null) {
                for (QuietHours hours : changes.quietHours()) {
                    if (hours.channel() == Channel.IN_APP) {
                        throw HttpStatusException.badRequest("The inbox has no quiet hours: it only shows what's new. Set them for PUSH"
                            + " or EMAIL.");
                    }
                    if (hours.from().equals(hours.to())) {
                        throw HttpStatusException.badRequest("Quiet hours for " + hours.channel() + " start and end at " + hours.from()
                            + ". Give an end after the start, or leave the channel out for none.");
                    }
                }
                if (changes.quietHours().stream().map(QuietHours::channel).distinct().count() != changes.quietHours().size()) {
                    throw HttpStatusException.badRequest("Quiet hours list a channel twice. Give each channel one window.");
                }
                store.replaceQuietHours(account, changes.quietHours());
            }
            return null;
        });
        return preferences(account);
    }

    /** Holds every notification but urgent ones until {@code snooze.until()}, up to 30 days away. */
    public Preferences snooze(String account, Snooze snooze) {
        Instant now = clock.instant();
        if (!snooze.until().isAfter(now) || snooze.until().isAfter(now.plus(SNOOZE_MAX))) {
            throw HttpStatusException.badRequest("A snooze ends between now and 30 days from now; " + snooze.until() + " doesn't.");
        }
        store.snooze(account, snooze.until());
        return preferences(account);
    }

    /** Ends {@code account}'s snooze. What it held goes out when the snooze would have ended. */
    public Preferences unsnooze(String account) {
        store.snooze(account, null);
        return preferences(account);
    }

    /** Mutes one key, such as a conversation, for a time or for good. */
    public Preferences mute(String account, Mute mute) {
        if (mute.until() != null && !mute.until().isAfter(clock.instant())) {
            throw HttpStatusException.badRequest("The mute of " + mute.key() + " ends at " + mute.until() + ", which has passed."
                + " Give a later time, or none to mute it for good.");
        }
        store.mute(account, mute.key(), mute.until());
        return preferences(account);
    }

    /** Unmutes one key. */
    public Preferences unmute(String account, String key) {
        store.unmute(account, key);
        return preferences(account);
    }

    /**
     * What was sent, with {@code marlin.notifications.record-only: true}.
     *
     * @throws IllegalStateException when these notifications really send
     */
    public TestNotifications recorded() {
        if (recorded == null) {
            throw new IllegalStateException("These notifications send for real, so nothing is recorded. Set"
                + " marlin.notifications.record-only: true in application-test.yml to record them instead.");
        }
        return recorded;
    }

    /** Builds {@link Notifications}. */
    public static final class Builder {
        private final Db db;
        private Clock clock = Clock.systemUTC();
        private Function<String, Locale> locales = account -> Locale.ENGLISH;
        private EventChannels live;
        private Object push;
        private Object mailer;
        private EmailAddresses emails;
        private Object queues;
        private String queueName = "notifications";
        private boolean recordOnly;
        private List<NotificationType> types;
        private final Map<Channel, NotificationChannel> channels = new EnumMap<>(Channel.class);

        private Builder(Db db) {
            this.db = Objects.requireNonNull(db, "Notifications need the Db their tables are in");
        }

        /**
         * {@code marlin.notifications.*}: {@code locale} (en), {@code queue} (notifications) and
         * {@code record-only}, for the dev and test profiles.
         */
        public Builder fromConfig(Config config) {
            String locale = config.getString("marlin.notifications.locale", "en");
            locales = account -> Locale.forLanguageTag(locale);
            queueName = config.getString("marlin.notifications.queue", queueName);
            recordOnly = config.getBoolean("marlin.notifications.record-only", false);
            if (recordOnly && !config.hasProfile("test") && !config.hasProfile("dev")) {
                throw new IllegalStateException("marlin.notifications.record-only is on outside the dev and test profiles, so no"
                    + " notification would reach anyone. Set it in application-test.yml only.");
            }
            return this;
        }

        /** Sends push through Firebase (ADR 0063). */
        public Builder push(dev.blackmarlin.firebase.Push push) {
            this.push = push;
            return this;
        }

        /** Sends email through marlin-mail; {@link #emails} says where each account's email goes. */
        public Builder mailer(dev.blackmarlin.mail.Mailer mailer) {
            this.mailer = mailer;
            return this;
        }

        /** Where each account's emails go. */
        public Builder emails(EmailAddresses emails) {
            this.emails = emails;
            return this;
        }

        /** Sends each channel on the queue, retried. */
        public Builder queues(dev.blackmarlin.queue.Queues queues) {
            this.queues = queues;
            return this;
        }

        /** Tells the account's open apps about new and read notifications, over server-sent events. */
        public Builder live(EventChannels live) {
            this.live = live;
            return this;
        }

        /** The language of each account's notifications; {@code marlin.notifications.locale} by default. */
        public Builder locale(Function<String, Locale> locales) {
            this.locales = Objects.requireNonNull(locales);
            return this;
        }

        /** Sends {@code channel} with {@code sender} instead of Marlin's own. */
        public Builder channel(Channel channel, NotificationChannel sender) {
            if (channel == Channel.IN_APP) {
                throw new IllegalArgumentException("The inbox is always the notifications table; give another channel.");
            }
            channels.put(channel, sender);
            return this;
        }

        /** The types, instead of the ones the processor registered. For tests of the battery itself. */
        public Builder types(List<NotificationType> types) {
            this.types = List.copyOf(types);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /** Records what would be sent instead of sending it; see {@link TestNotifications}. */
        public Builder recordOnly(boolean recordOnly) {
            this.recordOnly = recordOnly;
            return this;
        }

        public Notifications build() {
            return new Notifications(this);
        }
    }
}
