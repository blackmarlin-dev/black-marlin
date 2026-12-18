package dev.blackmarlin.scheduler;

import dev.blackmarlin.redis.Redis;
import java.time.Duration;
import java.time.Instant;

/** Claims each run with a Redis key per job and tick ({@code SET NX}), which expires on its own. */
public final class RedisJobLock implements JobLock {

    private final Redis redis;
    private final String instance;

    public RedisJobLock(Redis redis) {
        this.redis = redis;
        this.instance = Instances.id();
    }

    @Override
    public boolean claim(String job, Instant tick, Duration hold) {
        return redis.setIfAbsent("jobs:" + job + ":" + tick.toEpochMilli(), instance, hold);
    }
}
