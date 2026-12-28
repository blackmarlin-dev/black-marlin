package dev.blackmarlin.queue;

import dev.blackmarlin.redis.Redis;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Jobs in Redis. Each operation is one Lua script, so claiming a job, moving due delayed jobs and
 * finishing a run are atomic, and any number of instances can work on a queue.
 *
 * <p>A queue's keys start with {@code queue:{<name>}:} after the app's Redis prefix: a hash per
 * job, and sorted sets for waiting, delayed, active, completed and failed jobs. The braces keep
 * a queue's keys in one slot of a Redis Cluster.
 */
public final class RedisQueueStore implements QueueStore {

    /** Moves due delayed jobs to waiting, and puts a job in waiting by priority, then order of arrival. */
    private static final String HELPERS = """
        local function enqueue(base, id)
          local p = tonumber(redis.call('HGET', base .. 'job:' .. id, 'priority') or '0')
          local seq = redis.call('INCR', base .. 'seq')
          redis.call('HSET', base .. 'job:' .. id, 'state', 'waiting')
          redis.call('ZADD', base .. 'wait', (100 - p) * 1e13 + seq, id)
        end
        local function promote(base, now)
          local due = redis.call('ZRANGEBYSCORE', base .. 'delayed', '-inf', now, 'LIMIT', 0, 1000)
          for _, id in ipairs(due) do
            redis.call('ZREM', base .. 'delayed', id)
            enqueue(base, id)
          end
        end
        local function held(base, id, owner)
          return redis.call('ZSCORE', base .. 'active', id) and redis.call('HGET', base .. 'job:' .. id, 'owner') == owner
        end
        """;

    private static final String ADD = HELPERS + """
        local base, id = KEYS[1], ARGV[1]
        local key = base .. 'job:' .. id
        if redis.call('EXISTS', key) == 1 then return 0 end
        redis.call('HSET', key, 'payload', ARGV[2], 'priority', ARGV[3], 'attempts', 0, 'max', ARGV[4], 'backoff', ARGV[5],
          'added', ARGV[6], 'run', ARGV[7])
        if ARGV[9] ~= '' then redis.call('HSET', key, 'trace', ARGV[9]) end
        if tonumber(ARGV[7]) > tonumber(ARGV[8]) then
          redis.call('HSET', key, 'state', 'delayed')
          redis.call('ZADD', base .. 'delayed', ARGV[7], id)
        else
          enqueue(base, id)
        end
        return 1
        """;

    private static final String CLAIM = HELPERS + """
        local base = KEYS[1]
        promote(base, ARGV[1])
        local popped = redis.call('ZPOPMIN', base .. 'wait')
        if #popped == 0 then return false end
        local id = popped[1]
        local key = base .. 'job:' .. id
        if redis.call('EXISTS', key) == 0 then return false end
        local attempts = redis.call('HINCRBY', key, 'attempts', 1)
        redis.call('HSET', key, 'state', 'active', 'owner', ARGV[3])
        redis.call('ZADD', base .. 'active', ARGV[2], id)
        local job = redis.call('HMGET', key, 'payload', 'max', 'backoff', 'added', 'trace')
        return {id, job[1], attempts, job[2], job[3], job[4], job[5] or ''}
        """;

    private static final String EXTEND = HELPERS + """
        local base = KEYS[1]
        for i = 3, #ARGV do
          if held(base, ARGV[i], ARGV[2]) then redis.call('ZADD', base .. 'active', ARGV[1], ARGV[i]) end
        end
        return 1
        """;

    /** ARGV: id, owner, outcome (completed, failed or release), now, run at, error. */
    private static final String FINISH = HELPERS + """
        local base, id = KEYS[1], ARGV[1]
        local key = base .. 'job:' .. id
        if not held(base, id, ARGV[2]) then return 0 end
        redis.call('ZREM', base .. 'active', id)
        redis.call('HDEL', key, 'owner')
        local outcome = ARGV[3]
        if outcome == 'release' then
          redis.call('HSET', key, 'error', ARGV[6], 'run', ARGV[5])
          if tonumber(ARGV[5]) > tonumber(ARGV[4]) then
            redis.call('HSET', key, 'state', 'delayed')
            redis.call('ZADD', base .. 'delayed', ARGV[5], id)
          else
            enqueue(base, id)
          end
        else
          redis.call('HSET', key, 'state', outcome, 'finished', ARGV[4])
          if outcome == 'failed' then redis.call('HSET', key, 'error', ARGV[6]) else redis.call('HDEL', key, 'error') end
          redis.call('ZADD', base .. outcome, ARGV[4], id)
        end
        return 1
        """;

    private static final String RECLAIM = HELPERS + """
        local base = KEYS[1]
        local expired = redis.call('ZRANGEBYSCORE', base .. 'active', '-inf', '(' .. ARGV[1])
        for _, id in ipairs(expired) do
          local key = base .. 'job:' .. id
          redis.call('ZREM', base .. 'active', id)
          redis.call('HDEL', key, 'owner')
          redis.call('HSET', key, 'error', ARGV[2])
          if tonumber(redis.call('HGET', key, 'attempts') or '0') >= tonumber(redis.call('HGET', key, 'max') or '1') then
            redis.call('HSET', key, 'state', 'failed', 'finished', ARGV[1])
            redis.call('ZADD', base .. 'failed', ARGV[1], id)
          else
            redis.call('HSET', key, 'run', ARGV[1])
            enqueue(base, id)
          end
        end
        return #expired
        """;

    private static final String TRIM = """
        local base = KEYS[1]
        for i, state in ipairs({'completed', 'failed'}) do
          local set = base .. state
          local extra = redis.call('ZCARD', set) - tonumber(ARGV[i])
          if extra > 0 then
            for _, id in ipairs(redis.call('ZRANGE', set, 0, extra - 1)) do redis.call('DEL', base .. 'job:' .. id) end
            redis.call('ZREMRANGEBYRANK', set, 0, extra - 1)
          end
        end
        return 1
        """;

    private static final String COUNTS = HELPERS + """
        local base = KEYS[1]
        promote(base, ARGV[1])
        return {redis.call('ZCARD', base .. 'wait'), redis.call('ZCARD', base .. 'delayed'), redis.call('ZCARD', base .. 'active'),
          redis.call('ZCARD', base .. 'completed'), redis.call('ZCARD', base .. 'failed')}
        """;

    /** ARGV: now, set, limit, newest first (1 or 0). Returns id, then the job's fields, for each job. */
    private static final String LIST = HELPERS + """
        local base = KEYS[1]
        promote(base, ARGV[1])
        local set, last = base .. ARGV[2], tonumber(ARGV[3]) - 1
        local ids
        if ARGV[4] == '1' then ids = redis.call('ZREVRANGE', set, 0, last) else ids = redis.call('ZRANGE', set, 0, last) end
        local out = {}
        for _, id in ipairs(ids) do
          table.insert(out, id)
          table.insert(out, redis.call('HGETALL', base .. 'job:' .. id))
        end
        return out
        """;

    private static final String REQUEUE = HELPERS + """
        local base, id = KEYS[1], ARGV[1]
        if redis.call('ZREM', base .. 'failed', id) == 0 then return 0 end
        local key = base .. 'job:' .. id
        redis.call('HSET', key, 'attempts', 0, 'run', ARGV[2])
        redis.call('HDEL', key, 'finished', 'error')
        enqueue(base, id)
        return 1
        """;

    private static final String REMOVE = """
        local base, id = KEYS[1], ARGV[1]
        for _, set in ipairs({'wait', 'delayed', 'active', 'completed', 'failed'}) do redis.call('ZREM', base .. set, id) end
        return redis.call('DEL', base .. 'job:' .. id)
        """;

    private final Redis redis;

    public RedisQueueStore(Redis redis) {
        this.redis = redis;
    }

    private Object run(String script, String queue, String... args) {
        return redis.eval(script, List.of("queue:{" + queue + "}:"), List.of(args));
    }

    private static String ms(Instant instant) {
        return Long.toString(instant.toEpochMilli());
    }

    private static Instant instant(Object ms) {
        return ms == null ? null : Instant.ofEpochMilli(Long.parseLong(ms.toString()));
    }

    private static int number(Object value) {
        return value == null ? 0 : Integer.parseInt(value.toString());
    }

    @Override
    public boolean add(NewJob j) {
        return (Long) run(ADD, j.queue(), j.id(), j.payload(), Integer.toString(j.priority()), Integer.toString(j.maxAttempts()),
            j.backoff(), ms(j.addedAt()), ms(j.runAt()), ms(j.addedAt()), j.trace() == null ? "" : j.trace()) == 1;
    }

    @Override
    public Optional<Claimed> claim(String queue, Instant now, Instant lockedUntil, String owner) {
        if (!(run(CLAIM, queue, ms(now), ms(lockedUntil), owner) instanceof List<?> job)) {
            return Optional.empty();
        }
        return Optional.of(new Claimed(queue, (String) job.get(0), (String) job.get(1), number(job.get(2)), number(job.get(3)),
            (String) job.get(4), instant(job.get(5)), job.size() > 6 && !"".equals(job.get(6)) ? (String) job.get(6) : null));
    }

    @Override
    public void extend(String queue, Collection<String> ids, Instant lockedUntil, String owner) {
        List<String> args = new ArrayList<>(List.of(ms(lockedUntil), owner));
        args.addAll(ids);
        run(EXTEND, queue, args.toArray(String[]::new));
    }

    private boolean finish(String queue, String id, String owner, String outcome, Instant now, Instant runAt, String error) {
        return (Long) run(FINISH, queue, id, owner, outcome, ms(now), ms(runAt), error == null ? "" : error) == 1;
    }

    @Override
    public boolean complete(String queue, String id, String owner, Instant now) {
        return finish(queue, id, owner, "completed", now, now, null);
    }

    @Override
    public boolean release(String queue, String id, String owner, Instant runAt, Instant now, String error) {
        return finish(queue, id, owner, "release", now, runAt, error);
    }

    @Override
    public boolean fail(String queue, String id, String owner, Instant now, String error) {
        return finish(queue, id, owner, "failed", now, now, error);
    }

    @Override
    public int reclaim(String queue, Instant now, String error) {
        return ((Long) run(RECLAIM, queue, ms(now), error)).intValue();
    }

    @Override
    public void trim(String queue, int keepCompleted, int keepFailed) {
        run(TRIM, queue, Integer.toString(keepCompleted), Integer.toString(keepFailed));
    }

    @Override
    public Map<State, Long> counts(String queue, Instant now) {
        List<?> counts = (List<?>) run(COUNTS, queue, ms(now));
        Map<State, Long> out = new EnumMap<>(State.class);
        State[] states = State.values();
        for (int i = 0; i < states.length; i++) {
            out.put(states[i], (Long) counts.get(i));
        }
        return out;
    }

    @Override
    public List<View> list(String queue, State state, int limit, Instant now) {
        String set = state == State.WAITING ? "wait" : state.key();
        boolean newestFirst = state == State.COMPLETED || state == State.FAILED;
        List<?> flat = (List<?>) run(LIST, queue, ms(now), set, Integer.toString(Math.max(limit, 1)), newestFirst ? "1" : "0");
        List<View> out = new ArrayList<>();
        for (int i = 0; i + 1 < flat.size() && out.size() < limit; i += 2) {
            List<?> pairs = (List<?>) flat.get(i + 1);
            Map<String, String> f = new HashMap<>();
            for (int k = 0; k + 1 < pairs.size(); k += 2) {
                f.put(pairs.get(k).toString(), pairs.get(k + 1).toString());
            }
            String error = f.get("error");
            out.add(new View((String) flat.get(i), state, f.get("payload"), number(f.get("priority")), number(f.get("attempts")),
                number(f.get("max")), instant(f.get("added")), instant(f.get("run")), instant(f.get("finished")),
                error == null || error.isEmpty() ? null : error));
        }
        return out;
    }

    @Override
    public boolean requeue(String queue, String id, Instant now) {
        return (Long) run(REQUEUE, queue, id, ms(now)) == 1;
    }

    @Override
    public boolean remove(String queue, String id) {
        return (Long) run(REMOVE, queue, id) == 1;
    }
}
