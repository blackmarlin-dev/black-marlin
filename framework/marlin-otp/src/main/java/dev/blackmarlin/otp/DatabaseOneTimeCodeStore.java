package dev.blackmarlin.accounts;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.security.OneTimeCodeStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;

/** One-time codes in {@code marlin_one_time_codes}, shared by every instance. Codes are stored as salted hashes. */
public final class DatabaseOneTimeCodeStore implements OneTimeCodeStore {

    private final Db db;

    public DatabaseOneTimeCodeStore(Db db) {
        this.db = db;
    }

    @Override
    public void save(Stored c) {
        Object[] values = {c.hash(), Times.of(c.issuedAt()), Times.of(c.expiresAt()), c.attempts(), c.purpose(), c.subject()};
        int updated = db.update("update marlin_one_time_codes set hash = ?, issued_at = ?, expires_at = ?, attempts = ?"
            + " where purpose = ? and subject = ?", values);
        if (updated == 0) {
            db.update("insert into marlin_one_time_codes (hash, issued_at, expires_at, attempts, purpose, subject)"
                + " values (?, ?, ?, ?, ?, ?)", values);
        }
    }

    @Override
    public Optional<Stored> find(String purpose, String subject) {
        return db.query("select purpose, subject, hash, issued_at, expires_at, attempts from marlin_one_time_codes"
            + " where purpose = ? and subject = ?", DatabaseOneTimeCodeStore::code, purpose, subject).stream().findFirst();
    }

    @Override
    public int recordAttempt(String purpose, String subject, String hash) {
        int updated = db.update("update marlin_one_time_codes set attempts = attempts + 1 where purpose = ? and subject = ?"
            + " and hash = ?", purpose, subject, hash);
        return updated == 0 ? 0 : find(purpose, subject).filter(c -> c.hash().equals(hash)).map(Stored::attempts).orElse(0);
    }

    @Override
    public boolean consume(String purpose, String subject, String hash) {
        return db.update("delete from marlin_one_time_codes where purpose = ? and subject = ? and hash = ?",
            purpose, subject, hash) == 1;
    }

    @Override
    public void delete(String purpose, String subject) {
        db.update("delete from marlin_one_time_codes where purpose = ? and subject = ?", purpose, subject);
    }

    /** Deletes codes that expired before {@code now}; run it now and then to keep the table small. */
    public int deleteExpired(Instant now) {
        return db.update("delete from marlin_one_time_codes where expires_at <= ?", Times.of(now));
    }

    private static Stored code(ResultSet row) throws SQLException {
        return new Stored(row.getString("purpose"), row.getString("subject"), row.getString("hash"),
            Times.read(row, "issued_at"), Times.read(row, "expires_at"), row.getInt("attempts"));
    }
}
