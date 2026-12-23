package dev.blackmarlin.locks;

import dev.blackmarlin.redis.Redis;
import java.time.Duration;
import java.util.List;

/**
 * Locks in Redis: a key per lock, {@code locks:<name>}, holding its owner and token and expiring
 * with the lease, and a counter per lock, {@code locks:<name>:token}, for the fencing tokens.
 * One Redis, not Redlock: if Redis loses its data, tokens start again, so keep it persistent
 * (AOF) when tokens guard writes.
 */
public final class RedisLocks implements LockStore {

    private static final String ACQUIRE = """
        if redis.call('EXISTS', KEYS[1]) == 1 then return -1 end
        local token = redis.call('INCR', KEYS[2])
        redis.call('SET', KEYS[1], ARGV[1] .. ' ' .. token, 'PX', ARGV[2])
        return token""";
    private static final String RENEW = """
        if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
        return 0""";
    private static final String RELEASE = """
        if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
        return 0""";

    private final Redis redis;

    public RedisLocks(Redis redis) {
        this.redis = redis;
    }

    @Override
    public long tryAcquire(String name, String owner, Duration lease) {
        return (Long) redis.eval(ACQUIRE, List.of("locks:" + name, "locks:" + name + ":token"),
            List.of(owner, Long.toString(lease.toMillis())));
    }

    @Override
    public boolean renew(String name, String owner, long token, Duration lease) {
        return ((Long) redis.eval(RENEW, List.of("locks:" + name), List.of(owner + " " + token,
            Long.toString(lease.toMillis())))) == 1;
    }

    @Override
    public void release(String name, String owner, long token) {
        redis.eval(RELEASE, List.of("locks:" + name), List.of(owner + " " + token));
    }
}
