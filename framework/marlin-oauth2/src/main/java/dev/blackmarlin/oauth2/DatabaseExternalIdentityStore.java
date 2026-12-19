package dev.blackmarlin.oauth2;

import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Db;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * Identities in {@code marlin_external_identities}, shared by every instance. The table comes from
 * {@code marlin_oauth2.sql}, which {@code marlin add oauth2} copies into the app's migrations.
 */
public final class DatabaseExternalIdentityStore implements ExternalIdentityStore {

    private static final String COLUMNS = "provider, subject, account_id, email, linked_at";

    private final Db db;

    public DatabaseExternalIdentityStore(Db db) {
        this.db = db;
    }

    @Override
    public Optional<ExternalIdentity> find(String provider, String subject) {
        return db.query("select " + COLUMNS + " from marlin_external_identities where provider = ? and subject = ?",
            DatabaseExternalIdentityStore::identity, provider, subject).stream().findFirst();
    }

    @Override
    public List<ExternalIdentity> forAccount(String accountId) {
        return db.query("select " + COLUMNS + " from marlin_external_identities where account_id = ? order by linked_at, provider",
            DatabaseExternalIdentityStore::identity, accountId);
    }

    @Override
    public boolean link(ExternalIdentity i) {
        try {
            db.update("insert into marlin_external_identities (" + COLUMNS + ") values (?, ?, ?, ?, ?)", i.provider(),
                i.subject(), i.accountId(), i.email(), i.linkedAt().atOffset(ZoneOffset.UTC));
            return true;
        } catch (DataException e) {
            // The primary key or the one-per-provider constraint: linked already, maybe a moment ago.
            if (e.getCause() instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public boolean unlink(String accountId, String provider) {
        return db.update("delete from marlin_external_identities where account_id = ? and provider = ?", accountId, provider) > 0;
    }

    private static ExternalIdentity identity(ResultSet row) throws SQLException {
        Instant linkedAt = row.getObject("linked_at", OffsetDateTime.class).toInstant();
        return new ExternalIdentity(row.getString("provider"), row.getString("subject"), row.getString("account_id"),
            row.getString("email"), linkedAt);
    }
}
