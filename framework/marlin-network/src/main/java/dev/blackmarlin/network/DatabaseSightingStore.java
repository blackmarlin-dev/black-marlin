package dev.blackmarlin.network;

import dev.blackmarlin.data.Db;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Sightings in {@code marlin_network_sightings} (see {@code marlin_network.sql}). */
public final class DatabaseSightingStore implements SightingStore {

    private static final String COLUMNS = "id, account_id, device_id, ip, ip_version, asn, isp, country, region, city, tor, vpn,"
        + " proxy, hosting, first_seen_at, last_seen_at, seen_count";

    private final Db db;

    public DatabaseSightingStore(Db db) {
        this.db = db;
    }

    @Override
    public void seen(Sighting s) {
        if (update(s) > 0) {
            return;
        }
        try {
            IpDetails d = s.details();
            db.update("insert into marlin_network_sightings (" + COLUMNS + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                s.id(), s.accountId(), s.deviceId(), s.ip(), s.version(), d.asn() == 0 ? null : d.asn(), d.isp(), d.country(),
                d.region(), d.city(), s.tor(), s.vpn(), s.proxy(), s.hosting(), at(s.firstSeen()), at(s.lastSeen()), s.count());
        } catch (RuntimeException e) {
            // Another instance added the row first.
            if (update(s) == 0) {
                throw e;
            }
        }
    }

    private int update(Sighting s) {
        IpDetails d = s.details();
        return db.update("update marlin_network_sightings set seen_count = seen_count + 1, last_seen_at = ?, asn = ?, isp = ?,"
                + " country = ?, region = ?, city = ?, tor = ?, vpn = ?, proxy = ?, hosting = ?"
                + " where account_id = ? and device_id = ? and ip = ?",
            at(s.lastSeen()), d.asn() == 0 ? null : d.asn(), d.isp(), d.country(), d.region(), d.city(), s.tor(), s.vpn(), s.proxy(),
            s.hosting(), s.accountId(), s.deviceId(), s.ip());
    }

    @Override
    public Optional<Instant> firstSeen(String accountId, String ip) {
        return db.queryOne("select first_seen_at from marlin_network_sightings where account_id = ? and ip = ?"
            + " order by first_seen_at fetch first 1 rows only", row -> read(row, "first_seen_at"), accountId, ip);
    }

    @Override
    public boolean any(String accountId) {
        return db.queryOne("select 1 as found from marlin_network_sightings where account_id = ? fetch first 1 rows only",
            row -> true, accountId).isPresent();
    }

    @Override
    public List<Sighting> forAccount(String accountId) {
        return db.query("select " + COLUMNS + " from marlin_network_sightings where account_id = ? order by last_seen_at desc",
            DatabaseSightingStore::sighting, accountId);
    }

    @Override
    public List<Sighting> recent(int limit) {
        return db.query("select " + COLUMNS + " from marlin_network_sightings order by last_seen_at desc fetch first " + Math.max(1, limit)
            + " rows only", DatabaseSightingStore::sighting);
    }

    @Override
    public int forget(String accountId) {
        return db.update("delete from marlin_network_sightings where account_id = ?", accountId);
    }

    @Override
    public int deleteNotSeenSince(Instant cutoff) {
        return db.update("delete from marlin_network_sightings where last_seen_at < ?", at(cutoff));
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

    private static Sighting sighting(ResultSet row) throws SQLException {
        IpDetails details = new IpDetails(row.getLong("asn"), row.getString("isp"), row.getString("country"), row.getString("region"),
            row.getString("city"));
        return new Sighting(row.getString("id"), row.getString("account_id"), row.getString("device_id"), row.getString("ip"),
            row.getInt("ip_version"), details, flag(row, "tor"), flag(row, "vpn"), flag(row, "proxy"), flag(row, "hosting"),
            read(row, "first_seen_at"), read(row, "last_seen_at"), row.getInt("seen_count"));
    }
}
