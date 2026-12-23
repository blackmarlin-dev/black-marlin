package dev.blackmarlin.locks;

import dev.blackmarlin.data.Db;
import java.time.Duration;
import java.util.Optional;

/**
 * Locks in the Postgres table {@code marlin_locks}, from the migration {@code marlin add locks}
 * writes. Leases are timed by the database's clock, so instances needn't agree on the time.
 */
public final class DatabaseLocks implements LockStore {

    private final Db db;

    public DatabaseLocks(Db db) {
        this.db = db;
    }

    @Override
    public long tryAcquire(String name, String owner, Duration lease) {
        // One statement: insert the lock, or take it over when it's free or its lease has lapsed.
        return db.queryOne("""
            insert into marlin_locks (name, owner, lease_until, token)
            values (?, ?, now() + ? * interval '1 millisecond', 1)
            on conflict (name) do update
                set owner = excluded.owner, lease_until = excluded.lease_until, token = marlin_locks.token + 1
                where marlin_locks.owner is null or marlin_locks.lease_until < now()
            returning token""", row -> row.getLong(1), name, owner, lease.toMillis()).orElse(-1L);
    }

    @Override
    public boolean renew(String name, String owner, long token, Duration lease) {
        return db.update("update marlin_locks set lease_until = now() + ? * interval '1 millisecond'"
            + " where name = ? and owner = ? and token = ?", lease.toMillis(), name, owner, token) == 1;
    }

    @Override
    public Optional<LockHolder> holder(String name) {
        return db.queryOne("select owner, token, greatest(0, extract(epoch from lease_until - now()) * 1000)::bigint"
            + " from marlin_locks where name = ? and owner is not null and lease_until > now()",
            row -> new LockHolder(row.getString(1), row.getLong(2), row.getLong(3)), name);
    }

    @Override
    public void release(String name, String owner, long token) {
        db.update("update marlin_locks set owner = null, lease_until = now() where name = ? and owner = ? and token = ?",
            name, owner, token);
    }
}
