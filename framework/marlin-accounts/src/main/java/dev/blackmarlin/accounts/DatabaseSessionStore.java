package dev.blackmarlin.accounts;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.security.Session;
import dev.blackmarlin.security.SessionStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;

/** Sessions in the {@code marlin_sessions} table (see {@code marlin_sessions.sql}), shared by every instance. */
public final class DatabaseSessionStore implements SessionStore {

    private static final String COLUMNS = "id_hash, subject, roles, permissions, csrf_token, created_at, last_seen_at, expires_at, amr";

    private final Db db;

    public DatabaseSessionStore(Db db) {
        this.db = db;
    }

    @Override
    public void save(Session s) {
        db.update("insert into marlin_sessions (" + COLUMNS + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            s.idHash(), s.subject(), Names.join(s.roles()), Names.join(s.permissions()), s.csrfToken(),
            Times.of(s.createdAt()), Times.of(s.lastSeenAt()), Times.of(s.expiresAt()), String.join(" ", s.amr()));
    }

    @Override
    public Optional<Session> find(String idHash) {
        return db.queryOne("select " + COLUMNS + " from marlin_sessions where id_hash = ?", DatabaseSessionStore::session, idHash);
    }

    @Override
    public void touch(String idHash, Instant lastSeenAt, Instant expiresAt) {
        db.update("update marlin_sessions set last_seen_at = ?, expires_at = ? where id_hash = ?",
            Times.of(lastSeenAt), Times.of(expiresAt), idHash);
    }

    @Override
    public void delete(String idHash) {
        db.update("delete from marlin_sessions where id_hash = ?", idHash);
    }

    @Override
    public int deleteAllFor(String subject) {
        return db.update("delete from marlin_sessions where subject = ?", subject);
    }

    /** Deletes sessions that expired before {@code now}; run it now and then to keep the table small. */
    public int deleteExpired(Instant now) {
        return db.update("delete from marlin_sessions where expires_at <= ?", Times.of(now));
    }

    private static Session session(ResultSet row) throws SQLException {
        return new Session(row.getString("id_hash"), row.getString("subject"), Names.split(row.getString("roles")),
            Names.split(row.getString("permissions")), row.getString("csrf_token"), Times.read(row, "created_at"),
            Times.read(row, "last_seen_at"), Times.read(row, "expires_at"),
            java.util.List.copyOf(Names.split(row.getString("amr"))));
    }
}
