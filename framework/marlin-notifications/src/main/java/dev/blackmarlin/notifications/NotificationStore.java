package dev.blackmarlin.notifications;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The SQL behind {@link Notifications}, on the tables in {@code marlin_notifications.sql}. Postgres only. */
final class NotificationStore {

    /** A stored notification, with what a channel needs to send it. */
    record Stored(UUID id, String account, String type, String key, Content content, String data, int count, Instant createdAt,
                  Instant readAt, UUID replacedBy, Instant withdrawnAt, Instant expiresAt) {
    }

    /** A delivery waiting for a digest, with its notification. */
    record Gathered(UUID delivery, Stored notification) {
    }

    /** A delivery waiting for its delay. */
    record Due(UUID notification, Channel channel) {
    }

    /** An account and channel with a digest due. */
    record DueDigest(String account, Channel channel) {
    }

    /** An account's time zone, snooze and digest time. */
    record Settings(String timeZone, Instant snoozedUntil, LocalTime digestAt, DayOfWeek digestDay) {
    }

    /** An account's choice for a type on a channel; nulls leave the type's defaults. */
    record Choice(String type, Channel channel, Boolean enabled, Frequency frequency) {
    }

    private static final String COLUMNS = "n.id, n.account, n.type, n.key, n.title, n.body, n.link, n.image, n.data::text as data,"
        + " n.count, n.created_at, n.read_at, n.replaced_by, n.withdrawn_at, n.expires_at";

    private final Db db;

    NotificationStore(Db db) {
        this.db = db;
    }

    /** Serialises work on one name, such as one account's key, until the transaction ends. */
    void lock(String name) {
        db.queryOne("select pg_advisory_xact_lock(hashtext(?))", row -> 1, "marlin-notifications:" + name);
    }

    // Notifications

    /** Stores {@code n}, with {@code record} as its data. */
    void insert(Stored n, Notifiable record) {
        Content c = n.content();
        db.update("insert into notifications (id, account, type, key, title, body, link, image, data, count, created_at, expires_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            n.id(), n.account(), n.type(), Sql.typed(n.key(), "varchar"), c.title(), Sql.typed(c.body(), "text"),
            Sql.typed(c.link() == null ? null : c.link().toString(), "varchar"),
            Sql.typed(c.image() == null ? null : c.image().toString(), "varchar"), Sql.json(record), n.count(),
            n.createdAt(), Sql.typed(n.expiresAt(), "timestamptz"));
    }

    /** The account's unread notification with {@code key} that's still in the inbox, if any. */
    Optional<Stored> unreadWithKey(String account, String key) {
        return db.queryOne("select " + COLUMNS + " from notifications n where n.account = ? and n.key = ? and n.read_at is null"
                + " and n.replaced_by is null and n.withdrawn_at is null order by n.created_at desc, n.id desc limit 1",
            NotificationStore::stored, account, key);
    }

    /** Takes the account's unread notifications with {@code key} out of the inbox, in favour of {@code by}. */
    void replace(String account, String key, UUID by) {
        db.update("update notifications set replaced_by = ? where account = ? and key = ? and read_at is null"
            + " and replaced_by is null and id <> ?", by, account, key, by);
    }

    Optional<Stored> find(UUID id) {
        return db.queryOne("select " + COLUMNS + " from notifications n where n.id = ?", NotificationStore::stored, id);
    }

    Optional<Stored> find(String account, UUID id) {
        return db.queryOne("select " + COLUMNS + " from notifications n where n.id = ? and n.account = ?",
            NotificationStore::stored, id, account);
    }

    /** Newest first, before the cursor's notification when there is one; replaced ones are left out. */
    List<Stored> page(String account, Instant beforeAt, UUID beforeId, int limit) {
        if (beforeAt == null) {
            return db.query("select " + COLUMNS + " from notifications n where n.account = ? and n.replaced_by is null"
                    + " order by n.created_at desc, n.id desc limit ?",
                NotificationStore::stored, account, limit);
        }
        return db.query("select " + COLUMNS + " from notifications n where n.account = ? and n.replaced_by is null"
                + " and (n.created_at, n.id) < (?, ?) order by n.created_at desc, n.id desc limit ?",
            NotificationStore::stored, account, beforeAt, beforeId, limit);
    }

    /** Unread notifications in the inbox; one with a key counts once, however many it replaced. */
    long unread(String account) {
        return db.queryOne("select count(*) from notifications where account = ? and read_at is null and replaced_by is null",
            row -> row.getLong(1), account).orElse(0L);
    }

    /** Marks {@code id} read, with the older unread ones its key replaced; returns the ids marked. */
    List<UUID> read(String account, UUID id, Instant at) {
        List<UUID> ids = db.query("update notifications u set read_at = ? from notifications n where n.id = ? and n.account = ?"
                + " and u.account = n.account and u.read_at is null"
                + " and (u.id = n.id or (n.key is not null and u.key = n.key and u.created_at <= n.created_at)) returning u.id",
            row -> row.getObject(1, UUID.class), at, id, account);
        readDeliveries(ids, at);
        return ids;
    }

    /** Marks all of the account's notifications read; returns how many in the inbox were unread. */
    int readAll(String account, Instant at) {
        List<Object[]> rows = db.query("update notifications set read_at = ? where account = ? and read_at is null"
                + " returning id, replaced_by is null",
            row -> new Object[] {row.getObject(1, UUID.class), row.getBoolean(2)}, at, account);
        readDeliveries(rows.stream().map(r -> (UUID) r[0]).toList(), at);
        return (int) rows.stream().filter(r -> (Boolean) r[1]).count();
    }

    /** Withdraws the account's notifications with {@code key}: read, and nothing more is sent. Returns their ids. */
    List<UUID> withdraw(String account, String key, Instant at) {
        List<UUID> ids = db.query("update notifications set read_at = coalesce(read_at, ?), withdrawn_at = ? where account = ?"
                + " and key = ? and withdrawn_at is null returning id",
            row -> row.getObject(1, UUID.class), at, at, account, key);
        readDeliveries(ids, at);
        return ids;
    }

    private void readDeliveries(List<UUID> ids, Instant at) {
        if (!ids.isEmpty()) {
            db.update("update notification_deliveries set status = 'READ', read_at = ?, updated_at = ? where notification_id = any(?)"
                + " and channel = 'IN_APP' and status in ('SENT', 'DELIVERED')", at, at, Sql.array("uuid", ids));
        }
    }

    // Deliveries

    /**
     * Records a delivery's status. {@code dueAt} and {@code gathered} say when a QUEUED one is sent,
     * and whether in a digest.
     */
    void delivery(UUID id, Stored n, Channel channel, DeliveryState status, String reason, String providerId, Instant dueAt,
                  boolean gathered, Instant at) {
        Instant sentAt = status == DeliveryState.SENT ? at : null;
        String shortReason = reason == null || reason.length() <= 500 ? reason : reason.substring(0, 497) + "...";
        db.update("insert into notification_deliveries (id, notification_id, account, type, channel, status, reason, provider_id,"
                + " due_at, gathered, created_at, updated_at, sent_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                + " on conflict (id) do update set status = excluded.status, reason = excluded.reason,"
                + " provider_id = coalesce(excluded.provider_id, notification_deliveries.provider_id), due_at = excluded.due_at,"
                + " gathered = excluded.gathered, updated_at = excluded.updated_at,"
                + " sent_at = coalesce(notification_deliveries.sent_at, excluded.sent_at)",
            id, n.id(), n.account(), n.type(), channel, status.name(), Sql.typed(shortReason, "varchar"),
            Sql.typed(providerId, "varchar"), Sql.typed(dueAt, "timestamptz"), gathered, at, at, Sql.typed(sentAt, "timestamptz"));
    }

    /** Moves the notification's delivery on {@code channel} to {@code status}, unless it's already past it. */
    boolean receipt(UUID notification, Channel channel, DeliveryState status, List<DeliveryState> earlier, Instant at) {
        String column = status == DeliveryState.DELIVERED ? "delivered_at" : "read_at";
        return db.update("update notification_deliveries set status = ?, " + column + " = ?, updated_at = ?"
                + " where notification_id = ? and channel = ? and status = any(?)",
            status.name(), at, at, notification, channel, Sql.array("varchar", earlier.stream().map(Enum::name).toList())) > 0;
    }

    /** Each delivery's channel and status, in the order of {@link Channel}: the inbox first. */
    List<DeliveryStatus> deliveries(UUID notification) {
        return db.query("select channel, status, reason, updated_at, sent_at, delivered_at, read_at from notification_deliveries"
                + " where notification_id = ?",
            row -> new DeliveryStatus(Channel.valueOf(row.getString(1)), DeliveryState.valueOf(row.getString(2)), row.getString(3),
                instant(row, "updated_at"), instant(row, "sent_at"), instant(row, "delivered_at"), instant(row, "read_at")),
            notification).stream().sorted(java.util.Comparator.comparing(DeliveryStatus::channel)).toList();
    }

    /** Whether a push for any of the notifications reached a device, so reading them elsewhere should clear them there. */
    boolean pushed(List<UUID> notifications) {
        return !notifications.isEmpty() && db.queryOne("select 1 from notification_deliveries where notification_id = any(?)"
            + " and channel = 'PUSH' and status in ('SENT', 'DELIVERED', 'READ') limit 1", row -> 1,
            Sql.array("uuid", notifications)).isPresent();
    }

    /** Messages sent to the account on {@code channel} since {@code since}; a digest counts once. */
    int sentSince(String account, Channel channel, Instant since) {
        return db.queryOne("select count(distinct coalesce(provider_id, id::text)) from notification_deliveries"
                + " where account = ? and channel = ? and sent_at >= ?",
            row -> row.getInt(1), account, channel, since).orElse(0);
    }

    /** Notifications of {@code type} sent to the account on {@code channel} since {@code since}. */
    int sentOfType(String account, String type, Channel channel, Instant since) {
        return db.queryOne("select count(*) from notification_deliveries where account = ? and type = ? and channel = ?"
                + " and sent_at >= ?",
            row -> row.getInt(1), account, type, channel, since).orElse(0);
    }

    /** What's waiting for the account's digest on {@code channel} and due by {@code now}, oldest first. */
    List<Gathered> gathered(String account, Channel channel, Instant now) {
        return db.query("select d.id as delivery_id, " + COLUMNS
                + " from notification_deliveries d join notifications n on n.id = d.notification_id"
                + " where d.account = ? and d.channel = ? and d.status = 'QUEUED' and d.gathered and d.due_at <= ?"
                + " order by n.created_at, n.id",
            row -> new Gathered(row.getObject("delivery_id", UUID.class), stored(row)), account, channel, now);
    }

    /** Puts a digest's deliveries off until {@code until}. */
    void redue(List<UUID> deliveries, Instant until, String reason, Instant at) {
        db.update("update notification_deliveries set due_at = ?, reason = ?, updated_at = ? where id = any(?)",
            until, reason, at, Sql.array("uuid", deliveries));
    }

    /** Deliveries whose delay is over by {@code now}. */
    List<Due> dueDelayed(Instant now) {
        return db.query("select notification_id, channel from notification_deliveries where status = 'QUEUED' and not gathered"
                + " and due_at <= ? order by due_at",
            row -> new Due(row.getObject(1, UUID.class), Channel.valueOf(row.getString(2))), now);
    }

    /** Accounts and channels with a digest due by {@code now}. */
    List<DueDigest> dueDigests(Instant now) {
        return db.query("select distinct account, channel from notification_deliveries where status = 'QUEUED' and gathered"
                + " and due_at <= ?",
            row -> new DueDigest(row.getString(1), Channel.valueOf(row.getString(2))), now);
    }

    // Bounces

    void bounce(String account, Channel channel, String reason, Instant at) {
        db.update("insert into notification_bounces (account, channel, reason, bounced_at) values (?, ?, ?, ?)"
                + " on conflict (account, channel) do update set reason = excluded.reason, bounced_at = excluded.bounced_at",
            account, channel, reason.length() > 500 ? reason.substring(0, 497) + "..." : reason, at);
    }

    /** When and why the account's address on {@code channel} bounced, if it did. */
    Optional<String> bounced(String account, Channel channel) {
        return db.queryOne("select bounced_at, reason from notification_bounces where account = ? and channel = ?",
            row -> instant(row, "bounced_at") + " (" + row.getString("reason") + ")", account, channel);
    }

    boolean clearBounce(String account, Channel channel) {
        return db.update("delete from notification_bounces where account = ? and channel = ?", account, channel) > 0;
    }

    // Settings

    /** The account's choices for {@code type}. */
    List<Choice> choices(String account, String type) {
        return db.query("select type, channel, enabled, frequency from notification_preferences where account = ? and type = ?",
            NotificationStore::choice, account, type);
    }

    /** Every choice of the account. */
    List<Choice> choices(String account) {
        return db.query("select type, channel, enabled, frequency from notification_preferences where account = ?",
            NotificationStore::choice, account);
    }

    /** Sets what's given of the account's choice for a type on a channel; a null leaves what was there. */
    void choose(String account, String type, Channel channel, Boolean enabled, Frequency frequency) {
        db.update("insert into notification_preferences (account, type, channel, enabled, frequency) values (?, ?, ?, ?, ?)"
                + " on conflict (account, type, channel) do update set"
                + " enabled = coalesce(excluded.enabled, notification_preferences.enabled),"
                + " frequency = coalesce(excluded.frequency, notification_preferences.frequency)",
            account, type, channel, Sql.typed(enabled, "boolean"), Sql.typed(frequency == null ? null : frequency.name(), "varchar"));
    }

    Settings settings(String account) {
        return db.queryOne("select time_zone, snoozed_until, digest_at, digest_day from notification_settings where account = ?",
            row -> new Settings(row.getString(1), instant(row, "snoozed_until"), row.getObject(3, LocalTime.class),
                row.getString(4) == null ? null : DayOfWeek.valueOf(row.getString(4))), account)
            .orElse(new Settings(null, null, null, null));
    }

    void timeZone(String account, String zone) {
        db.update("insert into notification_settings (account, time_zone) values (?, ?)"
            + " on conflict (account) do update set time_zone = excluded.time_zone", account, zone);
    }

    void digestTime(String account, LocalTime at, DayOfWeek day) {
        db.update("insert into notification_settings (account, digest_at, digest_day) values (?, ?, ?)"
                + " on conflict (account) do update set digest_at = coalesce(excluded.digest_at, notification_settings.digest_at),"
                + " digest_day = coalesce(excluded.digest_day, notification_settings.digest_day)",
            account, Sql.typed(at, "time"), Sql.typed(day == null ? null : day.name(), "varchar"));
    }

    void snooze(String account, Instant until) {
        db.update("insert into notification_settings (account, snoozed_until) values (?, ?)"
                + " on conflict (account) do update set snoozed_until = excluded.snoozed_until",
            account, Sql.typed(until, "timestamptz"));
    }

    List<QuietHours> quietHours(String account) {
        return db.query("select channel, starts_at, ends_at from notification_quiet_hours where account = ? order by channel",
            row -> new QuietHours(Channel.valueOf(row.getString(1)), row.getObject(2, LocalTime.class),
                row.getObject(3, LocalTime.class)), account);
    }

    void replaceQuietHours(String account, List<QuietHours> hours) {
        db.update("delete from notification_quiet_hours where account = ?", account);
        for (QuietHours h : hours) {
            db.update("insert into notification_quiet_hours (account, channel, starts_at, ends_at) values (?, ?, ?, ?)",
                account, h.channel(), h.from(), h.to());
        }
    }

    List<Cap> caps(String account) {
        return db.query("select channel, per_day from notification_caps where account = ? order by channel",
            row -> new Cap(Channel.valueOf(row.getString(1)), row.getInt(2)), account);
    }

    void replaceCaps(String account, List<Cap> caps) {
        db.update("delete from notification_caps where account = ?", account);
        for (Cap cap : caps) {
            db.update("insert into notification_caps (account, channel, per_day) values (?, ?, ?)", account, cap.channel(),
                cap.perDay());
        }
    }

    List<Mute> mutes(String account, Instant now) {
        return db.query("select key, until from notification_mutes where account = ? and (until is null or until > ?) order by key",
            row -> new Mute(row.getString(1), instant(row, "until")), account, now);
    }

    boolean muted(String account, String key, Instant now) {
        return db.queryOne("select 1 from notification_mutes where account = ? and key = ? and (until is null or until > ?)",
            row -> 1, account, key, now).isPresent();
    }

    void mute(String account, String key, Instant until) {
        db.update("insert into notification_mutes (account, key, until) values (?, ?, ?)"
                + " on conflict (account, key) do update set until = excluded.until",
            account, key, Sql.typed(until, "timestamptz"));
    }

    void unmute(String account, String key) {
        db.update("delete from notification_mutes where account = ? and key = ?", account, key);
    }

    private static Choice choice(ResultSet row) throws SQLException {
        Object enabled = row.getObject(3);
        String frequency = row.getString(4);
        return new Choice(row.getString(1), Channel.valueOf(row.getString(2)), enabled == null ? null : (Boolean) enabled,
            frequency == null ? null : Frequency.valueOf(frequency));
    }

    private static Stored stored(ResultSet row) throws SQLException {
        String link = row.getString("link");
        String image = row.getString("image");
        Content content = new Content(row.getString("title"), row.getString("body"), link == null ? null : java.net.URI.create(link),
            image == null ? null : java.net.URI.create(image));
        return new Stored(row.getObject("id", UUID.class), row.getString("account"), row.getString("type"), row.getString("key"),
            content, row.getString("data"), row.getInt("count"), instant(row, "created_at"), instant(row, "read_at"),
            row.getObject("replaced_by", UUID.class), instant(row, "withdrawn_at"), instant(row, "expires_at"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
