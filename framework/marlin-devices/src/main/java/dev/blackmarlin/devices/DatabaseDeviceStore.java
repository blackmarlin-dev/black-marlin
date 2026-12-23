package dev.blackmarlin.devices;

import dev.blackmarlin.data.Db;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Devices in {@code marlin_devices} and {@code marlin_device_sign_ins} (see {@code marlin_devices.sql}). */
public final class DatabaseDeviceStore implements DeviceStore {

    private static final String COLUMNS = "id, account_id, key_hash, name, platform, browser, os, os_version, app_version, model,"
        + " manufacturer, screen, timezone, language, biometrics, emulator, rooted, first_seen_at, last_seen_at, trusted_until,"
        + " signed_out_at";

    private final Db db;

    public DatabaseDeviceStore(Db db) {
        this.db = db;
    }

    @Override
    public Optional<StoredDevice> find(String accountId, String keyHash) {
        return db.queryOne("select " + COLUMNS + " from marlin_devices where account_id = ? and key_hash = ?",
            DatabaseDeviceStore::device, accountId, keyHash);
    }

    @Override
    public Optional<StoredDevice> findById(String id) {
        return db.queryOne("select " + COLUMNS + " from marlin_devices where id = ?", DatabaseDeviceStore::device, id);
    }

    @Override
    public List<StoredDevice> forAccount(String accountId) {
        return db.query("select " + COLUMNS + " from marlin_devices where account_id = ? order by last_seen_at desc",
            DatabaseDeviceStore::device, accountId);
    }

    @Override
    public List<StoredDevice> recent(int limit) {
        return db.query("select " + COLUMNS + " from marlin_devices order by last_seen_at desc fetch first " + Math.max(1, limit)
            + " rows only", DatabaseDeviceStore::device);
    }

    @Override
    public int count(String accountId) {
        return db.queryOne("select count(*) as n from marlin_devices where account_id = ?", row -> row.getInt("n"), accountId)
            .orElse(0);
    }

    @Override
    public void insert(StoredDevice d) {
        DeviceDetails x = d.details();
        db.update("insert into marlin_devices (" + COLUMNS + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            d.id(), d.accountId(), d.keyHash(), d.name(), x.platform(), x.browser(), x.os(), x.osVersion(), x.appVersion(),
            x.model(), x.manufacturer(), x.screen(), x.timezone(), x.language(), x.biometrics(), x.emulator(), x.rooted(),
            at(d.firstSeen()), at(d.lastSeen()), at(d.trustedUntil()), at(d.signedOutAt()));
    }

    @Override
    public void update(StoredDevice d) {
        DeviceDetails x = d.details();
        db.update("update marlin_devices set name = ?, platform = ?, browser = ?, os = ?, os_version = ?, app_version = ?,"
                + " model = ?, manufacturer = ?, screen = ?, timezone = ?, language = ?, biometrics = ?, emulator = ?, rooted = ?,"
                + " last_seen_at = ?, trusted_until = ?, signed_out_at = ? where id = ?",
            d.name(), x.platform(), x.browser(), x.os(), x.osVersion(), x.appVersion(), x.model(), x.manufacturer(), x.screen(),
            x.timezone(), x.language(), x.biometrics(), x.emulator(), x.rooted(), at(d.lastSeen()), at(d.trustedUntil()),
            at(d.signedOutAt()), d.id());
    }

    @Override
    public void link(String deviceId, SignIn signIn, Instant at) {
        db.update("insert into marlin_device_sign_ins (device_id, family, session_hash, created_at) values (?, ?, ?, ?)",
            deviceId, signIn.family(), signIn.sessionHash(), at(at));
    }

    @Override
    public List<SignIn> signIns(String deviceId) {
        return db.query("select family, session_hash from marlin_device_sign_ins where device_id = ?",
            row -> new SignIn(row.getString("family"), row.getString("session_hash")), deviceId);
    }

    @Override
    public void unlinkAll(String deviceId) {
        db.update("delete from marlin_device_sign_ins where device_id = ?", deviceId);
    }

    @Override
    public int deleteNotSeenSince(Instant cutoff) {
        db.update("delete from marlin_device_sign_ins where device_id in (select id from marlin_devices where last_seen_at < ?)",
            at(cutoff));
        return db.update("delete from marlin_devices where last_seen_at < ?", at(cutoff));
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant read(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Boolean flag(ResultSet row, String column) throws SQLException {
        boolean value = row.getBoolean(column);
        return row.wasNull() ? null : value;
    }

    private static StoredDevice device(ResultSet row) throws SQLException {
        DeviceDetails details = new DeviceDetails(row.getString("platform"), row.getString("browser"), row.getString("os"),
            row.getString("os_version"), row.getString("app_version"), row.getString("model"), row.getString("manufacturer"),
            row.getString("screen"), row.getString("timezone"), row.getString("language"), flag(row, "biometrics"),
            flag(row, "emulator"), flag(row, "rooted"));
        return new StoredDevice(row.getString("id"), row.getString("account_id"), row.getString("key_hash"), row.getString("name"),
            details, read(row, "first_seen_at"), read(row, "last_seen_at"), read(row, "trusted_until"), read(row, "signed_out_at"));
    }
}
