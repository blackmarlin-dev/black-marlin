package dev.blackmarlin.queue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Jobs in Postgres, in the {@code marlin_queue_jobs} table ({@code marlin add queue} writes its
 * migration). Workers on any number of instances claim jobs with {@code FOR UPDATE SKIP LOCKED},
 * so each job runs once at a time and claims don't wait on each other.
 *
 * <p>A job added inside a transaction on the same {@link Db} is part of it: it exists only if the
 * transaction commits, together with the rows written beside it.
 */
public final class DatabaseQueueStore implements QueueStore {

    private static final String COLUMNS = "id, state, payload, priority, attempts, max_attempts, added_at, run_at, finished_at, error";

    private static final System.Logger LOG = System.getLogger(DatabaseQueueStore.class.getName());

    private final Db db;
    /** Whether marlin_queue_jobs has the trace column (ADR 0076); checked on first use. */
    private volatile Boolean traced;

    public DatabaseQueueStore(Db db) {
        this.db = db;
    }

    /**
     * Whether jobs keep their trace. Tables made before ADR 0076 lack the column; they keep working,
     * and workers start a new trace for each job until the migration adds it.
     */
    private boolean traced() {
        Boolean known = traced;
        if (known == null) {
            known = db.queryOne("select count(*) from pg_attribute where attrelid = to_regclass('marlin_queue_jobs')"
                + " and attname = 'trace' and not attisdropped", r -> r.getLong(1) > 0).orElse(false);
            if (!known) {
                LOG.log(System.Logger.Level.WARNING, "marlin_queue_jobs has no trace column, so each job's worker starts a new"
                    + " trace instead of continuing the one that added the job. Run `marlin add queue` to write the migration"
                    + " that adds it, or add one with: alter table marlin_queue_jobs add column trace text;");
            }
            traced = known;
        }
        return known;
    }

    @Override
    public boolean transactional() {
        return true;
    }

    @Override
    public boolean add(NewJob j) {
        if (j.trace() != null && traced()) {
            return db.update("insert into marlin_queue_jobs (queue, id, payload, state, priority, attempts, max_attempts, backoff,"
                + " run_at, added_at, trace) values (?, ?, ?, 'waiting', ?, 0, ?, ?, ?, ?, ?) on conflict (queue, id) do nothing",
                j.queue(), j.id(), j.payload(), j.priority(), j.maxAttempts(), j.backoff(), j.runAt(), j.addedAt(), j.trace()) == 1;
        }
        return db.update("insert into marlin_queue_jobs (queue, id, payload, state, priority, attempts, max_attempts, backoff,"
            + " run_at, added_at) values (?, ?, ?, 'waiting', ?, 0, ?, ?, ?, ?) on conflict (queue, id) do nothing",
            j.queue(), j.id(), j.payload(), j.priority(), j.maxAttempts(), j.backoff(), j.runAt(), j.addedAt()) == 1;
    }

    @Override
    public Optional<Claimed> claim(String queue, Instant now, Instant lockedUntil, String owner) {
        boolean withTrace = traced();
        return db.queryOne("update marlin_queue_jobs set state = 'active', attempts = attempts + 1, locked_until = ?, locked_by = ?"
            + " where queue = ? and id = (select id from marlin_queue_jobs where queue = ? and state = 'waiting' and run_at <= ?"
            + " order by priority desc, run_at, added_at, id limit 1 for update skip locked)"
            + " returning id, payload, attempts, max_attempts, backoff, added_at" + (withTrace ? ", trace" : ""),
            r -> new Claimed(queue, r.getString(1), r.getString(2), r.getInt(3), r.getInt(4), r.getString(5), instant(r, 6),
                withTrace ? r.getString(7) : null),
            lockedUntil, owner, queue, queue, now);
    }

    @Override
    public void extend(String queue, Collection<String> ids, Instant lockedUntil, String owner) {
        db.update("update marlin_queue_jobs set locked_until = ? where queue = ? and id = any(?) and state = 'active' and locked_by = ?",
            lockedUntil, queue, Sql.array("text", List.copyOf(ids)), owner);
    }

    @Override
    public boolean complete(String queue, String id, String owner, Instant now) {
        return db.update("update marlin_queue_jobs set state = 'completed', finished_at = ?, error = null, locked_until = null,"
            + " locked_by = null where queue = ? and id = ? and state = 'active' and locked_by = ?", now, queue, id, owner) == 1;
    }

    @Override
    public boolean release(String queue, String id, String owner, Instant runAt, Instant now, String error) {
        return db.update("update marlin_queue_jobs set state = 'waiting', run_at = ?, error = ?, locked_until = null, locked_by = null"
            + " where queue = ? and id = ? and state = 'active' and locked_by = ?", runAt, error, queue, id, owner) == 1;
    }

    @Override
    public boolean fail(String queue, String id, String owner, Instant now, String error) {
        return db.update("update marlin_queue_jobs set state = 'failed', finished_at = ?, error = ?, locked_until = null,"
            + " locked_by = null where queue = ? and id = ? and state = 'active' and locked_by = ?", now, error, queue, id, owner) == 1;
    }

    @Override
    public int reclaim(String queue, Instant now, String error) {
        return db.update("update marlin_queue_jobs set"
            + " state = case when attempts >= max_attempts then 'failed' else 'waiting' end,"
            + " finished_at = case when attempts >= max_attempts then ? else null end,"
            + " run_at = ?, error = ?, locked_until = null, locked_by = null"
            + " where queue = ? and state = 'active' and locked_until < ?", now, now, error, queue, now);
    }

    @Override
    public void trim(String queue, int keepCompleted, int keepFailed) {
        for (Object[] keep : new Object[][] {{"completed", keepCompleted}, {"failed", keepFailed}}) {
            db.update("delete from marlin_queue_jobs where queue = ? and state = ? and id in (select id from marlin_queue_jobs"
                + " where queue = ? and state = ? order by finished_at desc offset ?)", queue, keep[0], queue, keep[0], keep[1]);
        }
    }

    @Override
    public Map<State, Long> counts(String queue, Instant now) {
        Map<State, Long> out = new EnumMap<>(State.class);
        for (State s : State.values()) {
            out.put(s, 0L);
        }
        db.query("select case when state = 'waiting' and run_at > ? then 'delayed' else state end, count(*)"
            + " from marlin_queue_jobs where queue = ? group by 1", r -> {
                out.put(State.valueOf(r.getString(1).toUpperCase(Locale.ROOT)), r.getLong(2));
                return null;
            }, now, queue);
        return out;
    }

    @Override
    public List<View> list(String queue, State state, int limit, Instant now) {
        String where = switch (state) {
            case WAITING -> "state = 'waiting' and run_at <= ? order by priority desc, run_at, added_at, id";
            case DELAYED -> "state = 'waiting' and run_at > ? order by run_at, id";
            case ACTIVE -> "state = 'active' order by locked_until, id";
            case COMPLETED -> "state = 'completed' order by finished_at desc, id";
            case FAILED -> "state = 'failed' order by finished_at desc, id";
        };
        Object[] params = state == State.WAITING || state == State.DELAYED ? new Object[] {queue, now, limit} : new Object[] {queue, limit};
        return db.query("select " + COLUMNS + " from marlin_queue_jobs where queue = ? and " + where + " limit ?",
            r -> new View(r.getString(1), state, r.getString(3), r.getInt(4), r.getInt(5), r.getInt(6), instant(r, 7),
                instant(r, 8), instant(r, 9), r.getString(10)),
            params);
    }

    @Override
    public boolean requeue(String queue, String id, Instant now) {
        return db.update("update marlin_queue_jobs set state = 'waiting', attempts = 0, run_at = ?, finished_at = null, error = null"
            + " where queue = ? and id = ? and state = 'failed'", now, queue, id) == 1;
    }

    @Override
    public boolean remove(String queue, String id) {
        return db.update("delete from marlin_queue_jobs where queue = ? and id = ?", queue, id) == 1;
    }

    private static Instant instant(ResultSet r, int column) throws SQLException {
        OffsetDateTime t = r.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
