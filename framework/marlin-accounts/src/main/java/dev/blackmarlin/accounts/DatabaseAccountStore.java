package dev.blackmarlin.accounts;

import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Db;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/** Accounts in the {@code marlin_accounts} table (see {@code marlin_accounts.sql}). */
public final class DatabaseAccountStore implements AccountStore {

    private static final String COLUMNS =
        "id, email, password_hash, roles, created_at, failed_sign_ins, locked_until, disabled";

    private final Db db;

    public DatabaseAccountStore(Db db) {
        this.db = db;
    }

    @Override
    public Optional<Account> findById(String id) {
        return db.queryOne("select " + COLUMNS + " from marlin_accounts where id = ?", DatabaseAccountStore::account, id);
    }

    @Override
    public Optional<Account> findByEmail(String email) {
        return db.queryOne("select " + COLUMNS + " from marlin_accounts where email = ?", DatabaseAccountStore::account, email);
    }

    @Override
    public boolean create(Account a) {
        try {
            db.update("insert into marlin_accounts (" + COLUMNS + ") values (?, ?, ?, ?, ?, ?, ?, ?)",
                a.id(), a.email(), a.passwordHash(), Names.join(a.roles()), Times.of(a.createdAt()), a.failedSignIns(),
                Times.of(a.lockedUntil()), a.disabled());
            return true;
        } catch (DataException e) {
            // The email's unique constraint: another registration got there first, maybe a moment ago.
            if (e.getCause() instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void update(Account a) {
        db.update("update marlin_accounts set email = ?, password_hash = ?, roles = ?, failed_sign_ins = ?,"
                + " locked_until = ?, disabled = ? where id = ?",
            a.email(), a.passwordHash(), Names.join(a.roles()), a.failedSignIns(), Times.of(a.lockedUntil()),
            a.disabled(), a.id());
    }

    @Override
    public int recordFailedSignIn(String id) {
        db.update("update marlin_accounts set failed_sign_ins = failed_sign_ins + 1 where id = ?", id);
        return db.queryOne("select failed_sign_ins from marlin_accounts where id = ?", row -> row.getInt(1), id).orElse(0);
    }

    private static Account account(ResultSet row) throws SQLException {
        return new Account(row.getString("id"), row.getString("email"), row.getString("password_hash"),
            Names.split(row.getString("roles")), Times.read(row, "created_at"), row.getInt("failed_sign_ins"),
            Times.read(row, "locked_until"), row.getBoolean("disabled"));
    }
}
