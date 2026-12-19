package dev.blackmarlin.accounts;

import dev.blackmarlin.data.Columns;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * Second factors in {@code marlin_second_factors} and {@code marlin_recovery_codes}. The TOTP
 * secret and the phone are encrypted with the {@code marlin.data.encryption} keys (ADR 0025), so a
 * copy of the table can't make an account's codes; recovery codes are SHA-256 hashes.
 */
public final class DatabaseSecondFactorStore implements SecondFactorStore {

    private static final String SECRET = "marlin_second_factors.totp_secret";
    private static final String PHONE = "marlin_second_factors.phone";

    private final Db db;

    public DatabaseSecondFactorStore(Db db) {
        this.db = db;
    }

    @Override
    public Optional<SecondFactors> find(String accountId) {
        List<SecondFactors> found = db.query("select account_id, totp_secret, totp_enabled_at, totp_last_step, email_codes, phone,"
            + " phone_verified_at from marlin_second_factors where account_id = ?", DatabaseSecondFactorStore::factors, accountId);
        return found.stream().findFirst();
    }

    @Override
    public void save(SecondFactors f) {
        Object[] values = {Sql.encrypt(f.totpSecret(), SECRET), Times.of(f.totpEnabledAt()), f.totpLastStep(), f.emailCodes(),
            Sql.encrypt(f.phone(), PHONE), Times.of(f.phoneVerifiedAt()), f.accountId()};
        int updated = db.update("update marlin_second_factors set totp_secret = ?, totp_enabled_at = ?, totp_last_step = ?,"
            + " email_codes = ?, phone = ?, phone_verified_at = ? where account_id = ?", values);
        if (updated == 0) {
            db.update("insert into marlin_second_factors (totp_secret, totp_enabled_at, totp_last_step, email_codes, phone,"
                + " phone_verified_at, account_id) values (?, ?, ?, ?, ?, ?, ?)", values);
        }
    }

    @Override
    public boolean useTotpStep(String accountId, long step) {
        return db.update("update marlin_second_factors set totp_last_step = ? where account_id = ? and totp_last_step < ?",
            step, accountId, step) == 1;
    }

    @Override
    public void replaceRecoveryCodes(String accountId, List<String> hashes) {
        db.update("delete from marlin_recovery_codes where account_id = ?", accountId);
        for (String hash : hashes) {
            db.update("insert into marlin_recovery_codes (account_id, hash) values (?, ?)", accountId, hash);
        }
    }

    @Override
    public boolean useRecoveryCode(String accountId, String hash) {
        return db.update("update marlin_recovery_codes set used_at = ? where account_id = ? and hash = ? and used_at is null",
            Times.of(java.time.Instant.now()), accountId, hash) == 1;
    }

    @Override
    public int recoveryCodesLeft(String accountId) {
        return db.query("select count(*) from marlin_recovery_codes where account_id = ? and used_at is null",
            row -> row.getInt(1), accountId).getFirst();
    }

    @Override
    public void delete(String accountId) {
        db.update("delete from marlin_recovery_codes where account_id = ?", accountId);
        db.update("delete from marlin_second_factors where account_id = ?", accountId);
    }

    private static SecondFactors factors(ResultSet row) throws SQLException {
        return new SecondFactors(row.getString("account_id"), Columns.decrypt(row, "totp_secret", SECRET),
            Times.read(row, "totp_enabled_at"), row.getLong("totp_last_step"), row.getBoolean("email_codes"),
            Columns.decryptString(row, "phone", PHONE), Times.read(row, "phone_verified_at"));
    }
}
