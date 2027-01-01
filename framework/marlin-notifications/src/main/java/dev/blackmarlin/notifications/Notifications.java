package dev.blackmarlin.notifications;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.EventChannels;
import dev.blackmarlin.core.http.EventStream;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Ids;
import dev.blackmarlin.notifications.NotificationStore.Choice;
import dev.blackmarlin.notifications.NotificationStore.Due;
import dev.blackmarlin.notifications.NotificationStore.DueDigest;
import dev.blackmarlin.notifications.NotificationStore.Gathered;
import dev.blackmarlin.notifications.NotificationStore.Settings;
import dev.blackmarlin.notifications.NotificationStore.Stored;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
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
import java.util.Optional;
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
 * decide: a channel turned off for the type or a muted key skips it; quiet hours, a snooze, a cap
 * or a chosen frequency gather it into a digest, unless the type is urgent.
 *
 * <p>A newer unread notification with the same key replaces the last in the inbox, standing for
 * both, and {@link #withdraw} takes notifications back by key. An account's open apps get
 * {@code notification.new} and {@code notification.read} on the server-sent events stream
 * {@link #live} subscribes, with the unread count for a badge, which each push carries too.
 */
public final class Notifications {

    /** The server-sent events channel of an account's inbox: {@code notifications:<account>}. */
    public static final String LIVE = "notifications:";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.notifications");
    private static final int PAGE = 20;
    private static final int PAGE_MAX = 100;
    private static final Duration SNOOZE_MAX = Duration.ofDays(30);
    private static final LocalTime DIGEST_AT = LocalTime.of(8, 0);
    private static final DayOfWeek DIGEST_DAY = DayOfWeek.MONDAY;
    private static final List<DeliveryState> BEFORE_DELIVERED = List.of(DeliveryState.SENT);
    private static final List<DeliveryState> BEFORE_READ = List.of(DeliveryState.SENT, DeliveryState.DELIVERED);

    private final Db db;
    private final NotificationStore store;
    private final Clock clock;
    private final Map<Class<?>, NotificationType> byClass = new HashMap<>();
    private final Map<String, NotificationType> byName = new LinkedHashMap<>();
    private final Map<Channel, NotificationChannel> channels = new EnumMap<>(Channel.class);
    private final Function<String, Locale> locales;
    private final Function<Digest, Content> digests;
    private final int ratePerHour;
    private final EventChannels live;
    private final TestNotifications recorded;
    private final NotificationQueue queue;
    private volatile ScheduledExecutorService later;

    private Notifications(Builder builder) {
        this.db = builder.db;
        this.store = new NotificationStore(builder.db);
        this.clock = builder.clock;
        this.locales = builder.locales;
        this.digests = builder.digests;
        this.ratePerHour = builder.ratePerHour;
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
                channels.put(Channel.PUSH, new PushChannel(builder.push, builder.clock));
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

    Instant now() {
        return clock.instant();
    }

    // Sending

    /** Sends {@code notification} to {@code account} with its type's defaults, and returns its id. */
    public UUID notify(String account, Notifiable notification) {
        return notify(account, notification, Delivery.defaults());
    }

    /**
     * Stores {@code notification} in {@code account}'s inbox, in the caller's transaction, and
     * sends it on each of its type's channels after the commit. With a key, it replaces the
     * account's unread notification with that key, and stands for both.
     *
     * @return the notification's id
     * @throws IllegalArgumentException when the record isn't a {@link Notification} type
     */
    public UUID notify(String account, Notifiable notification, Delivery delivery) {
        Objects.requireNonNull(account, "notify needs the account to send to");
        Objects.requireNonNull(notification, "notify needs a notification");
        Delivery how = delivery == null ? Delivery.defaults() : delivery;
        NotificationType type = typeOf(notification);
        Locale locale = locales.apply(account);
        UUID id = Ids.uuidV7();
        String key = how.key();
        Instant now = clock.instant();
        Instant expiresAt = how.ttl() == null ? null : now.plus(how.ttl());
        Instant sendAt = how.delay() == null || how.delay().isZero() ? null : now.plus(how.delay());
        db.inTransaction(() -> {
            int count = 1;
            UUID replaces = null;
            if (key != null) {
                store.lock(account + ":" + key);
                Optional<Stored> last = store.unreadWithKey(account, key);
                if (last.isPresent()) {
                    count = last.get().count() + 1;
                    replaces = last.get().id();
                }
            }
            int total = count;
            Content content = Objects.requireNonNull(notification.content(locale, total),
                () -> notification.getClass().getSimpleName() + ".content(...) returned null; return Content.of(\"...\").");
            Stored stored = new Stored(id, account, type.type(), key, content, Json.write(notification), total, now, null, null, null,
                expiresAt);
            store.insert(stored, notification);
            if (replaces != null) {
                store.replace(account, key, id);
            }
            store.delivery(deliveryId(id, Channel.IN_APP), stored, Channel.IN_APP, DeliveryState.SENT, null, null, null, false, now);
            UUID replaced = replaces;
            db.afterCommit(() -> {
                long unread = store.unread(account);
                if (recorded != null) {
                    recorded.kept(id, account, type, key, content, notification, total, unread);
                }
                Map<String, Object> event = new LinkedHashMap<>();
                event.put("item", item(stored));
                event.put("replaces", replaced);
                event.put("unread", unread);
                publish(account, "notification.new", event);
            });
            for (Channel channel : type.channels()) {
                if (channel == Channel.IN_APP) {
                    continue;
                }
                if (sendAt != null) {
                    record(deliveryId(id, channel), stored, channel, DeliveryState.QUEUED, "delayed until " + sendAt, null, sendAt,
                        false, now);
                }
                schedule(id, channel, sendAt);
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
     * Withdraws {@code account}'s notifications with {@code key}, such as a conversation read on
     * another device: they're read in the inbox, what's still waiting to send is skipped, and a
     * silent push clears them from the account's devices.
     *
     * @return how many were withdrawn
     */
    public int withdraw(String account, String key) {
        Objects.requireNonNull(key, "withdraw needs the key the notifications were sent with");
        Instant now = clock.instant();
        return db.inTransaction(() -> {
            List<UUID> ids = store.withdraw(account, key, now);
            if (!ids.isEmpty()) {
                boolean pushed = store.pushed(ids);
                db.afterCommit(() -> {
                    long unread = store.unread(account);
                    publish(account, "notification.read", readEvent(null, key, ids, unread));
                    if (pushed) {
                        clear(new Withdrawal(account, key, List.of(), unread));
                    }
                });
            }
            return ids.size();
        });
    }

    /**
     * Sends what's due at the clock's time: deliveries whose delay is over, and digests. The queue,
     * or a timer without one, does this on time; tests call it after moving the clock, since
     * {@code record-only} schedules nothing. Returns how many deliveries and digests it ran.
     */
    public int sendDue() {
        Instant now = clock.instant();
        int ran = 0;
        for (Due due : store.dueDelayed(now)) {
            try {
                deliver(due.notification(), due.channel());
            } catch (NotificationChannel.Failed e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't send notification " + due.notification() + " on " + due.channel() + ": "
                    + e.getMessage());
            }
            ran++;
        }
        for (DueDigest due : store.dueDigests(now)) {
            try {
                sendDigest(due.account(), due.channel());
            } catch (NotificationChannel.Failed e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't send a digest on " + due.channel() + ": " + e.getMessage());
            }
            ran++;
        }
        return ran;
    }

    /** Where one delivery stands, or why it shouldn't go. */
    private record Verdict(DeliveryState state, String reason) {
    }

    /** Sends later, in a digest at {@code until}. */
    private record Gather(Instant until, String reason) {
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
        UUID delivery = deliveryId(id, channel);
        Instant now = clock.instant();
        NotificationType type = byName.get(n.type());
        Verdict verdict = check(n, type, channel, now, true);
        if (verdict != null) {
            record(delivery, n, channel, verdict.state(), verdict.reason(), null, null, false, now);
            return;
        }
        if (!type.urgent()) {
            Gather gather = gather(n, type, channel, now);
            if (gather != null) {
                record(delivery, n, channel, DeliveryState.QUEUED, gather.reason(), null, gather.until(), true, now);
                scheduleDigest(n.account(), channel, gather.until());
                return;
            }
        }
        transmit(channel, single(n, type, store.unread(n.account())), List.of(new Gathered(delivery, n)), null);
    }

    /** Why {@code n} shouldn't go on {@code channel} now, or null when it should. */
    private Verdict check(Stored n, NotificationType type, Channel channel, Instant now, boolean rateLimited) {
        String account = n.account();
        if (type == null) {
            return skipped("the app no longer has type " + n.type());
        }
        if (n.withdrawnAt() != null) {
            return skipped("withdrawn");
        }
        if (n.replacedBy() != null) {
            return skipped("replaced by a newer notification with key " + n.key());
        }
        if (n.readAt() != null) {
            return skipped("read already");
        }
        if (n.expiresAt() != null && !now.isBefore(n.expiresAt())) {
            return new Verdict(DeliveryState.EXPIRED, "its time to live ended at " + n.expiresAt());
        }
        Choice choice = choice(account, type, channel);
        if (!enabled(type, channel, choice)) {
            return skipped("turned off for " + type.type());
        }
        if (n.key() != null && !type.required() && store.muted(account, n.key(), now)) {
            return skipped("muted: " + n.key());
        }
        if (!channels.containsKey(channel)) {
            return skipped(channel + " isn't set up. " + setUp(channel));
        }
        Optional<String> bounced = store.bounced(account, channel);
        if (bounced.isPresent()) {
            return skipped("the account's " + channel + " address bounced at " + bounced.get() + ". Fix it, then call"
                + " notifications.clearBounce(account, Channel." + channel + ").");
        }
        if (rateLimited && ratePerHour > 0
                && store.sentOfType(account, type.type(), channel, now.minus(Duration.ofHours(1))) >= ratePerHour) {
            return skipped("over the rate limit of " + ratePerHour + " an hour for " + type.type() + " on " + channel
                + " (marlin.notifications.rate.per-hour)");
        }
        return null;
    }

    private static Verdict skipped(String reason) {
        return new Verdict(DeliveryState.SKIPPED, reason);
    }

    /** When {@code n} waits for a digest: held by a snooze or quiet hours, a chosen frequency, or a cap. */
    private Gather gather(Stored n, NotificationType type, Channel channel, Instant now) {
        String account = n.account();
        Settings settings = store.settings(account);
        Gather hold = held(account, channel, now, settings);
        if (hold != null) {
            return hold;
        }
        Frequency frequency = frequency(type, channel, choice(account, type, channel));
        if (frequency != Frequency.INSTANT) {
            return new Gather(nextDigest(frequency, settings, now), "in the " + frequency.name().toLowerCase(Locale.ROOT) + " digest");
        }
        for (Cap cap : store.caps(account)) {
            if (cap.channel() == channel) {
                ZonedDateTime local = now.atZone(zone(settings.timeZone()));
                Instant today = local.toLocalDate().atStartOfDay(local.getZone()).toInstant();
                if (store.sentSince(account, channel, today) >= cap.perDay()) {
                    ZonedDateTime tomorrow = local.toLocalDate().plusDays(1).atTime(digestAt(settings)).atZone(local.getZone());
                    return new Gather(tomorrow.toInstant(), "over the cap of " + cap.perDay() + " a day");
                }
            }
        }
        return null;
    }

    /**
     * Sends the account's digest on {@code channel}: what's gathered and due, less what's since been
     * read, withdrawn, replaced or turned off. One notification left goes as itself. The queue's
     * worker calls it; a retryable failure is thrown, so the queue tries again.
     */
    void sendDigest(String account, Channel channel) {
        db.inTransaction(() -> {
            store.lock("digest:" + account + ":" + channel);
            Instant now = clock.instant();
            List<Gathered> due = store.gathered(account, channel, now);
            if (due.isEmpty()) {
                return null;
            }
            Settings settings = store.settings(account);
            Gather hold = held(account, channel, now, settings);
            if (hold != null) {
                store.redue(due.stream().map(Gathered::delivery).toList(), hold.until(), hold.reason(), now);
                scheduleDigest(account, channel, hold.until());
                return null;
            }
            List<Gathered> keep = new ArrayList<>();
            for (Gathered g : due) {
                Verdict verdict = check(g.notification(), byName.get(g.notification().type()), channel, now, false);
                if (verdict != null) {
                    record(g.delivery(), g.notification(), channel, verdict.state(), verdict.reason(), null, null, false, now);
                } else {
                    keep.add(g);
                }
            }
            if (keep.isEmpty()) {
                return null;
            }
            long unread = store.unread(account);
            if (keep.size() == 1) {
                Stored n = keep.getFirst().notification();
                transmit(channel, single(n, byName.get(n.type()), unread), keep, null);
            } else {
                List<InboxItem> items = keep.stream().map(g -> item(g.notification())).toList();
                Content content = digests.apply(new Digest(account, channel, locales.apply(account), items));
                transmit(channel, new NotificationChannel.Outgoing(Ids.uuidV7(), account, null, null, content, null, 1, unread, null,
                    items), keep, "in a digest of " + keep.size());
            }
            return null;
        });
    }

    private static NotificationChannel.Outgoing single(Stored n, NotificationType type, long unread) {
        return new NotificationChannel.Outgoing(n.id(), n.account(), type, n.key(), n.content(), n.data(), n.count(), unread,
            n.expiresAt(), List.of());
    }

    /** Sends {@code message} on {@code channel}, and records the outcome on each of {@code deliveries}. */
    private void transmit(Channel channel, NotificationChannel.Outgoing message, List<Gathered> deliveries, String sentReason) {
        try {
            String providerId = channels.get(channel).send(message);
            Instant at = clock.instant();
            for (Gathered d : deliveries) {
                record(d.delivery(), d.notification(), channel, DeliveryState.SENT, sentReason, providerId, null, false, at);
            }
        } catch (NotificationChannel.Skipped e) {
            recordAll(deliveries, channel, DeliveryState.SKIPPED, e.getMessage());
        } catch (NotificationChannel.Bounced e) {
            store.bounce(message.account(), channel, String.valueOf(e.getMessage()), clock.instant());
            recordAll(deliveries, channel, DeliveryState.BOUNCED, e.getMessage());
        } catch (NotificationChannel.Failed e) {
            recordAll(deliveries, channel, DeliveryState.FAILED, e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            recordAll(deliveries, channel, DeliveryState.FAILED, String.valueOf(e.getMessage()));
            throw new NotificationChannel.Failed(String.valueOf(e.getMessage()), true, e);
        }
    }

    private void recordAll(List<Gathered> deliveries, Channel channel, DeliveryState state, String reason) {
        Instant at = clock.instant();
        for (Gathered d : deliveries) {
            record(d.delivery(), d.notification(), channel, state, reason, null, null, false, at);
        }
    }

    private void record(UUID delivery, Stored n, Channel channel, DeliveryState status, String reason, String providerId,
                        Instant dueAt, boolean gathered, Instant at) {
        store.delivery(delivery, n, channel, status, reason, providerId, dueAt, gathered, at);
        if (recorded != null && status != DeliveryState.SENT) {
            recorded.notSent(n.id(), channel, n.account(), n.type(), status == DeliveryState.QUEUED ? "held: " + reason : reason);
        }
    }

    private static UUID deliveryId(UUID notification, Channel channel) {
        return UUID.nameUUIDFromBytes((notification + ":" + channel).getBytes(StandardCharsets.UTF_8));
    }

    /** Sends {@code id} on {@code channel} at {@code at}, or after the commit: on the queue, or a virtual thread. */
    private void schedule(UUID id, Channel channel, Instant at) {
        if (recorded != null) {
            if (at == null) {
                db.afterCommit(() -> later(id, channel, null));
            }
        } else if (queue != null) {
            queue.add(id, channel, at);
        } else {
            db.afterCommit(() -> later(id, channel, at));
        }
    }

    private void scheduleDigest(String account, Channel channel, Instant at) {
        if (recorded != null) {
            return;
        }
        if (queue != null) {
            queue.digest(account, channel, at);
            return;
        }
        Runnable send = () -> {
            try {
                sendDigest(account, channel);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't send a digest on " + channel + ": " + e.getMessage()
                    + ". Add marlin-queue (`marlin add queue`) and build Notifications with .queues(queues) to retry.");
            }
        };
        db.afterCommit(() -> scheduler().schedule(send, Math.max(0, Duration.between(clock.instant(), at).toMillis()),
            TimeUnit.MILLISECONDS));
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

    /** Clears notifications from the account's devices, after the commit, where the push channel can. */
    private void clear(Withdrawal withdrawal) {
        NotificationChannel push = channels.get(Channel.PUSH);
        if (push == null) {
            return;
        }
        Runnable send = () -> {
            try {
                push.withdraw(withdrawal);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't clear notifications from the account's devices: " + e.getMessage());
            }
        };
        if (recorded != null) {
            send.run();
        } else {
            Thread.ofVirtual().name("marlin-notifications-withdraw").start(send);
        }
    }

    private Gather held(String account, Channel channel, Instant now, Settings settings) {
        if (settings.snoozedUntil() != null && settings.snoozedUntil().isAfter(now)) {
            return new Gather(settings.snoozedUntil(), "snoozed until " + settings.snoozedUntil());
        }
        ZonedDateTime local = now.atZone(zone(settings.timeZone()));
        for (QuietHours hours : store.quietHours(account)) {
            if (hours.channel() == channel && hours.covers(local.toLocalTime())) {
                ZonedDateTime end = local.with(hours.to());
                if (!end.isAfter(local)) {
                    end = end.plusDays(1);
                }
                return new Gather(end.toInstant(), "quiet hours until " + hours.to());
            }
        }
        return null;
    }

    /** When the next digest of {@code frequency} goes, in the account's time zone. */
    private static Instant nextDigest(Frequency frequency, Settings settings, Instant now) {
        ZonedDateTime local = now.atZone(zone(settings.timeZone()));
        ZonedDateTime next = switch (frequency) {
            case INSTANT -> local;
            case HOURLY -> local.truncatedTo(ChronoUnit.HOURS).plusHours(1);
            case DAILY -> {
                ZonedDateTime at = local.with(digestAt(settings));
                yield at.isAfter(local) ? at : at.plusDays(1);
            }
            case WEEKLY -> {
                DayOfWeek day = settings.digestDay() == null ? DIGEST_DAY : settings.digestDay();
                ZonedDateTime at = local.with(TemporalAdjusters.nextOrSame(day)).with(digestAt(settings));
                yield at.isAfter(local) ? at : at.plusWeeks(1);
            }
        };
        return next.toInstant();
    }

    private static LocalTime digestAt(Settings settings) {
        return settings.digestAt() == null ? DIGEST_AT : settings.digestAt();
    }

    private static ZoneId zone(String name) {
        try {
            return name == null ? ZoneOffset.UTC : ZoneId.of(name);
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }

    private Choice choice(String account, NotificationType type, Channel channel) {
        return store.choices(account, type.type()).stream().filter(c -> c.channel() == channel).findFirst().orElse(null);
    }

    /** Whether {@code channel} is on for the type: the account's choice, else the type's channels. */
    private static boolean enabled(NotificationType type, Channel channel, Choice choice) {
        if (!type.channels().contains(channel) && channel != Channel.IN_APP) {
            return false;
        }
        if (type.required() || channel == Channel.IN_APP) {
            return true;
        }
        return choice == null || choice.enabled() == null || choice.enabled();
    }

    /** How often the account gets the type on {@code channel}: its choice, if the type still offers it, else the default. */
    private static Frequency frequency(NotificationType type, Channel channel, Choice choice) {
        if (type.urgent() || channel == Channel.IN_APP) {
            return Frequency.INSTANT;
        }
        return choice != null && choice.frequency() != null && type.frequencies().contains(choice.frequency())
            ? choice.frequency() : type.defaultFrequency();
    }

    // The inbox

    /** The newest page of {@code account}'s inbox. */
    public Inbox inbox(String account) {
        return inbox(account, null, PAGE);
    }

    /**
     * A page of {@code account}'s inbox, newest first. A notification with a key stands for the
     * older unread ones it replaced; its {@code count} says how many.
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

    /**
     * Marks one of {@code account}'s notifications read, with the older ones its key replaced,
     * tells its open apps, and clears it from devices a push reached.
     */
    public void read(String account, UUID id) {
        owned(account, id);
        Instant now = clock.instant();
        db.inTransaction(() -> {
            List<UUID> ids = store.read(account, id, now);
            if (!ids.isEmpty()) {
                boolean pushed = store.pushed(ids);
                db.afterCommit(() -> {
                    long unread = store.unread(account);
                    publish(account, "notification.read", readEvent(id, null, ids, unread));
                    if (pushed) {
                        clear(new Withdrawal(account, null, ids, unread));
                    }
                });
            }
            return null;
        });
    }

    /** Marks all of {@code account}'s notifications read, and returns how many were unread. */
    public int readAll(String account) {
        Instant now = clock.instant();
        return db.inTransaction(() -> {
            int count = store.readAll(account, now);
            if (count > 0) {
                db.afterCommit(() -> {
                    long unread = store.unread(account);
                    publish(account, "notification.read", readEvent(null, null, List.of(), unread));
                    clear(new Withdrawal(account, null, List.of(), unread));
                });
            }
            return count;
        });
    }

    /** Records what a client reports about a push: delivered to the device, or opened. */
    public void report(String account, UUID id, Receipt receipt) {
        report(account, id, receipt, Channel.PUSH);
    }

    /**
     * Records what a client reports about a notification on {@code channel}: delivered, to the
     * device or the open app, or opened, which also marks it read everywhere.
     */
    public void report(String account, UUID id, Receipt receipt, Channel channel) {
        owned(account, id);
        if (channel == Channel.EMAIL) {
            throw HttpStatusException.badRequest("Clients report receipts for PUSH and IN_APP; email doesn't say when it arrives or"
                + " is read.");
        }
        Instant now = clock.instant();
        switch (receipt) {
            case DELIVERED -> store.receipt(id, channel, DeliveryState.DELIVERED, BEFORE_DELIVERED, now);
            case OPENED -> {
                store.receipt(id, channel, DeliveryState.READ, BEFORE_READ, now);
                read(account, id);
            }
        }
    }

    /** How far a notification got on each channel, the inbox included. */
    public List<DeliveryStatus> deliveries(UUID id) {
        return store.deliveries(id);
    }

    /** The furthest any of the notification's deliveries got, or empty when there's no such notification. */
    public Optional<DeliveryState> status(UUID id) {
        return store.deliveries(id).stream().map(DeliveryStatus::status).max(Comparator.comparingInt(DeliveryState::rank));
    }

    /**
     * Sends to the account's address on {@code channel} again after it bounced, such as once the
     * account has changed its email. Returns whether it had bounced.
     */
    public boolean clearBounce(String account, Channel channel) {
        return store.clearBounce(account, channel);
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

    private static Map<String, Object> readEvent(UUID id, String key, List<UUID> ids, long unread) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", id);
        event.put("key", key);
        event.put("ids", ids);
        event.put("unread", unread);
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
            c.image() == null ? null : c.image().toString(), n.data() == null ? null : Json.parse(n.data()), n.count(),
            n.createdAt(), n.readAt());
    }

    // Settings

    /** {@code account}'s settings: every type with its channels, quiet hours, snooze, mutes, caps and digest time. */
    public Preferences preferences(String account) {
        Map<String, Choice> chosen = new HashMap<>();
        for (Choice choice : store.choices(account)) {
            chosen.put(choice.type() + "/" + choice.channel(), choice);
        }
        List<TypeSetting> types = byName.values().stream()
            .sorted(Comparator.comparing(NotificationType::type))
            .map(type -> new TypeSetting(type.type(), type.description(), type.required(), type.urgent(),
                type.urgent() ? List.of(Frequency.INSTANT) : type.frequencies(),
                type.channels().stream().filter(c -> c != Channel.IN_APP)
                    .map(c -> {
                        Choice choice = chosen.get(type.type() + "/" + c);
                        return new ChannelSetting(c, enabled(type, c, choice), frequency(type, c, choice));
                    }).toList()))
            .toList();
        Settings settings = store.settings(account);
        Instant now = clock.instant();
        Instant snoozed = settings.snoozedUntil() != null && settings.snoozedUntil().isAfter(now) ? settings.snoozedUntil() : null;
        return new Preferences(types, store.quietHours(account), settings.timeZone() == null ? "UTC" : settings.timeZone(), snoozed,
            store.mutes(account, now), store.caps(account), digestAt(settings),
            settings.digestDay() == null ? DIGEST_DAY : settings.digestDay());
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
                change(account, change);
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
            if (changes.caps() != null) {
                for (Cap cap : changes.caps()) {
                    if (cap.channel() == Channel.IN_APP) {
                        throw HttpStatusException.badRequest("The inbox has no cap: it keeps every notification. Cap PUSH or EMAIL.");
                    }
                    if (cap.perDay() < 1) {
                        throw HttpStatusException.badRequest("A cap of " + cap.perDay() + " a day on " + cap.channel()
                            + " would send nothing. Give 1 or more, or turn the channel off for the types instead.");
                    }
                }
                if (changes.caps().stream().map(Cap::channel).distinct().count() != changes.caps().size()) {
                    throw HttpStatusException.badRequest("Caps list a channel twice. Give each channel one cap.");
                }
                store.replaceCaps(account, changes.caps());
            }
            if (changes.digestAt() != null || changes.digestDay() != null) {
                store.digestTime(account, changes.digestAt(), changes.digestDay());
            }
            return null;
        });
        return preferences(account);
    }

    private void change(String account, ChannelChange change) {
        NotificationType type = byName.get(change.type());
        if (type == null) {
            throw HttpStatusException.badRequest("There's no notification type " + change.type() + ". The app's types are: "
                + String.join(", ", byName.keySet()) + ".");
        }
        if (change.channel() == Channel.IN_APP || !type.channels().contains(change.channel())) {
            throw HttpStatusException.badRequest(type.type() + " isn't sent by " + change.channel() + ". Its channels are: "
                + type.channels().stream().filter(c -> c != Channel.IN_APP).map(Enum::name).toList() + ".");
        }
        if (change.on() == null && change.frequency() == null) {
            throw HttpStatusException.badRequest("The change to " + type.type() + " on " + change.channel() + " says neither on nor"
                + " frequency. Give one or both.");
        }
        if (type.required() && Boolean.FALSE.equals(change.on())) {
            throw HttpStatusException.badRequest(type.type() + " can't be turned off: the app needs every account to get it.");
        }
        if (change.frequency() != null) {
            List<Frequency> offered = type.urgent() ? List.of(Frequency.INSTANT) : type.frequencies();
            if (!offered.contains(change.frequency())) {
                throw HttpStatusException.badRequest(type.type() + " can be sent " + String.join(" or ",
                    offered.stream().map(Enum::name).toList()) + ", not " + change.frequency() + ".");
            }
        }
        store.choose(account, type.type(), change.channel(), change.on(), change.frequency());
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
        private Function<Digest, Content> digests = Digest::standard;
        private int ratePerHour = 100;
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
         * {@code marlin.notifications.*}: {@code locale} (en), {@code queue} (notifications),
         * {@code rate.per-hour} (100) and {@code record-only}, for the dev and test profiles.
         */
        public Builder fromConfig(Config config) {
            String locale = config.getString("marlin.notifications.locale", "en");
            locales = account -> Locale.forLanguageTag(locale);
            queueName = config.getString("marlin.notifications.queue", queueName);
            ratePerHour = config.getInt("marlin.notifications.rate.per-hour", ratePerHour);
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

        /** Sends each channel and digest on the queue, retried. */
        public Builder queues(dev.blackmarlin.queue.Queues queues) {
            this.queues = queues;
            return this;
        }

        /** The queue's name, {@code marlin.notifications.queue} (notifications) by default. */
        public Builder queue(String name) {
            this.queueName = Objects.requireNonNull(name);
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

        /** What a digest says, such as in the account's language; by default the count, then each title. */
        public Builder digests(Function<Digest, Content> digests) {
            this.digests = Objects.requireNonNull(digests);
            return this;
        }

        /**
         * The most notifications of one type an account gets on one channel in an hour, so a bug
         * can't send a thousand pushes; the rest stay in the inbox. 0 for no limit.
         */
        public Builder ratePerHour(int ratePerHour) {
            if (ratePerHour < 0) {
                throw new IllegalArgumentException("marlin.notifications.rate.per-hour is " + ratePerHour
                    + "; give 0 for no limit, or the most an hour.");
            }
            this.ratePerHour = ratePerHour;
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
