package dev.blackmarlin.accounts;

import dev.blackmarlin.data.Db;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;

/** Refresh tokens in the {@code marlin_refresh_tokens} table (see {@code marlin_accounts.sql}). */
public final class DatabaseRefreshTokenStore implements RefreshTokenStore {

    private final Db db;

    public DatabaseRefreshTokenStore(Db db) {
        this.db = db;
    }

    @Override
    public void save(RefreshToken t) {
        db.update("insert into marlin_refresh_tokens (hash, family, account_id, expires_at, used_at, revoked, amr, auth_time)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?)",
            t.hash(), t.family(), t.accountId(), Times.of(t.expiresAt()), Times.of(t.usedAt()), t.revoked(),
            String.join(" ", t.amr()), Times.of(t.authTime()));
    }

    @Override
    public Optional<RefreshToken> find(String hash) {
        return db.queryOne("select hash, family, account_id, expires_at, used_at, revoked, amr, auth_time from marlin_refresh_tokens"
            + " where hash = ?", DatabaseRefreshTokenStore::token, hash);
    }

    @Override
    public boolean markUsed(String hash, Instant at) {
        return db.update("update marlin_refresh_tokens set used_at = ? where hash = ? and used_at is null and not revoked",
            Times.of(at), hash) == 1;
    }

    @Override
    public void revokeFamily(String family) {
        db.update("update marlin_refresh_tokens set revoked = true where family = ?", family);
    }

    @Override
    public void revokeAll(String accountId) {
        db.update("update marlin_refresh_tokens set revoked = true where account_id = ?", accountId);
    }

    /** Deletes tokens that expired before {@code before}; run it now and then to keep the table small. */
    public int deleteExpired(Instant before) {
        return db.update("delete from marlin_refresh_tokens where expires_at < ?", Times.of(before));
    }

    private static RefreshToken token(ResultSet row) throws SQLException {
        return new RefreshToken(row.getString("hash"), row.getString("family"), row.getString("account_id"),
            Times.read(row, "expires_at"), Times.read(row, "used_at"), row.getBoolean("revoked"),
            java.util.Arrays.stream(row.getString("amr").split(" ")).filter(m -> !m.isEmpty()).toList(),
            Times.read(row, "auth_time"));
    }
}
