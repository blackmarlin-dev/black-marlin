package dev.blackmarlin.scheduler;

import dev.blackmarlin.data.Db;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

/**
 * Claims each run with a row in {@code marlin_job_runs}: the first instance to insert the job and
 * tick runs it. Rows older than a week are deleted as new ones are added. The table comes from
 * the migration {@code marlin add scheduler} writes.
 */
public final class DatabaseJobLock implements JobLock {

    private static final Duration KEEP = Duration.ofDays(7);

    private final Db db;
    private final String instance;
    private volatile Instant cleaned = Instant.EPOCH;

    public DatabaseJobLock(Db db) {
        this.db = db;
        this.instance = Instances.id();
    }

    @Override
    public boolean claim(String job, Instant tick, Duration hold) {
        int inserted = db.update("insert into marlin_job_runs (job, tick, instance, claimed_at) values (?, ?, ?, ?)"
            + " on conflict do nothing", job, Timestamp.from(tick), instance, Timestamp.from(Instant.now()));
        Instant now = Instant.now();
        if (Duration.between(cleaned, now).toHours() >= 1) {
            cleaned = now;
            db.update("delete from marlin_job_runs where tick < ?", Timestamp.from(now.minus(KEEP)));
        }
        return inserted == 1;
    }
}
