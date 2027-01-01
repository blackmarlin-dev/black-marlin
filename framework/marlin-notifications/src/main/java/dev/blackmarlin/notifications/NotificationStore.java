package dev.blackmarlin.notifications;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The SQL behind {@link Notifications}, on the tables in {@code marlin_notifications.sql}. Postgres only. */
final class NotificationStore {

    /** A stored notification, with what a channel needs to send it. */
    record Stored(UUID id, String account, String type, String key, Content content, String data, Instant createdAt,
                  Instant readAt) {
    }

    /** An account's quiet hours, snooze and time zone. */
    record Settings(String timeZone, Instant snoozedUntil) {
    }

    private static final String COLUMNS = "id, account, type, key, title, body, link, image, data::text as data, created_at, read_at";

    private final Db db;

    NotificationStore(Db db) {
        this.db = db;
    }

    // Notifications

    /** Stores {@code n}, with {@code record} as its data. */
    void insert(Stored n, Notifiable record) {
        Content c = n.content();
        db.update("insert into notifications (id, account, type, key, title, body, link, image, data, created_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            n.id(), n.account(), n.type(), Sql.typed(n.key(), "varchar"), c.title(), Sql.typed(c.body(), "text"),
            Sql.typed(c.link() == null ? null : c.link().toString(), "varchar"),
            Sql.typed(c.image() == null ? null : c.image().toString(), "varchar"), Sql.json(record),
            n.createdAt());
    }

    Optional<Stored> find(UUID id) {
        return db.queryOne("select " + COLUMNS + " from notifications where id = ?", NotificationStore::stored, id);
    }

    Optional<Stored> find(String account, UUID id) {
        return db.queryOne("select " + COLUMNS + " from notifications where id = ? and account = ?", NotificationStore::stored,
            id, account);
    }

    /** Newest first, before the cursor's notification when there is one. */
    List<Stored> page(String account, Instant beforeAt, UUID beforeId, int limit) {
        if (beforeAt == null) {
            return db.query("select " + COLUMNS + " from notifications where account = ? order by created_at desc, id desc limit ?",
                NotificationStore::stored, account, limit);
        }
        return db.query("select " + COLUMNS + " from notifications where account = ? and (created_at, id) < (?, ?)"
                + " order by created_at desc, id desc limit ?",
            NotificationStore::stored, account, beforeAt, beforeId, limit);
    }

    long unread(String account) {
        return db.queryOne("select count(*) from notifications where account = ? and read_at is null", row -> row.getLong(1), account)
            .orElse(0L);
    }

    boolean read(String account, UUID id, Instant at) {
        return db.update("update notifications set read_at = ? where id = ? and account = ? and read_at is null", at, id, account) > 0;
    }

    int readAll(String account, Instant at) {
        return db.update("update notifications set read_at = ? where account = ? and read_at is null", at, account);
    }

    // Deliveries

    void delivery(UUID id, UUID notification, Channel channel, String status, String reason, String providerId, Instant at) {
        db.update("insert into notification_deliveries (id, notification_id, channel, status, reason, provider_id, created_at,"
                + " updated_at) values (?, ?, ?, ?, ?, ?, ?, ?)"
                + " on conflict (id) do update set status = excluded.status, reason = excluded.reason,"
                + " provider_id = coalesce(excluded.provider_id, notification_deliveries.provider_id), updated_at = excluded.updated_at",
            id, notification, channel, status, Sql.typed(reason, "varchar"), Sql.typed(providerId, "varchar"), at, at);
    }

    /** Moves the notification's deliveries on {@code channel} to {@code status}, unless they're already past it. */
    void receipt(UUID notification, Channel channel, String status, List<String> earlier, Instant at) {
        db.update("update notification_deliveries set status = ?, updated_at = ? where notification_id = ? and channel = ?"
                + " and status = any(?)",
            status, at, notification, channel, Sql.array("varchar", earlier));
    }

    /** Each delivery's channel and status, for tests and the admin screen. */
    List<DeliveryStatus> deliveries(UUID notification) {
        return db.query("select channel, status, reason from notification_deliveries where notification_id = ? order by created_at",
            row -> new DeliveryStatus(Channel.valueOf(row.getString(1)), row.getString(2), row.getString(3)), notification);
    }

    // Settings

    /** Channels the account turned on or off for {@code type}: channel → enabled. */
    List<ChannelSetting> channelSettings(String account, String type) {
        return db.query("select channel, enabled from notification_preferences where account = ? and type = ?",
            row -> new ChannelSetting(Channel.valueOf(row.getString(1)), row.getBoolean(2)), account, type);
    }

    /** Every channel setting of the account: type, channel, enabled. */
    List<Object[]> allChannelSettings(String account) {
        return db.query("select type, channel, enabled from notification_preferences where account = ?",
            row -> new Object[] {row.getString(1), Channel.valueOf(row.getString(2)), row.getBoolean(3)}, account);
    }

    void channelSetting(String account, String type, Channel channel, boolean enabled) {
        db.update("insert into notification_preferences (account, type, channel, enabled) values (?, ?, ?, ?)"
                + " on conflict (account, type, channel) do update set enabled = excluded.enabled",
            account, type, channel, enabled);
    }

    Settings settings(String account) {
        return db.queryOne("select time_zone, snoozed_until from notification_settings where account = ?",
            row -> new Settings(row.getString(1), instant(row, "snoozed_until")), account).orElse(new Settings(null, null));
    }

    void timeZone(String account, String zone) {
        db.update("insert into notification_settings (account, time_zone) values (?, ?)"
            + " on conflict (account) do update set time_zone = excluded.time_zone", account, zone);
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

    private static Stored stored(ResultSet row) throws SQLException {
        String link = row.getString("link");
        String image = row.getString("image");
        Content content = new Content(row.getString("title"), row.getString("body"), link == null ? null : java.net.URI.create(link),
            image == null ? null : java.net.URI.create(image));
        return new Stored(row.getObject("id", UUID.class), row.getString("account"), row.getString("type"), row.getString("key"),
            content, row.getString("data"), instant(row, "created_at"), instant(row, "read_at"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
