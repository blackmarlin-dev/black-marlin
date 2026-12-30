package dev.blackmarlin.firebase;

import dev.blackmarlin.data.Db;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Push tokens in {@code marlin_push_tokens}, shared by every instance. The table comes from
 * {@code marlin_push_tokens.sql}, which {@code marlin add firebase} copies into the app's
 * migrations.
 */
public final class DatabasePushTokens implements PushTokens {

    private final Db db;

    public DatabasePushTokens(Db db) {
        this.db = db;
    }

    @Override
    public void register(String accountId, String token, String platform, Instant now) {
        db.inTransaction(tx -> {
            tx.update("delete from marlin_push_tokens where token = ?", token);
            return tx.update("insert into marlin_push_tokens (token, account_id, platform, created_at) values (?, ?, ?, ?)",
                token, accountId, platform, now.atOffset(ZoneOffset.UTC));
        });
    }

    @Override
    public boolean remove(String accountId, String token) {
        return db.update("delete from marlin_push_tokens where account_id = ? and token = ?", accountId, token) > 0;
    }

    @Override
    public void remove(String token) {
        db.update("delete from marlin_push_tokens where token = ?", token);
    }

    @Override
    public List<PushToken> forAccount(String accountId) {
        return db.query("select token, account_id, platform, created_at from marlin_push_tokens where account_id = ?"
            + " order by created_at desc", DatabasePushTokens::token, accountId);
    }

    private static PushToken token(ResultSet row) throws SQLException {
        return new PushToken(row.getString("token"), row.getString("account_id"), row.getString("platform"),
            row.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
