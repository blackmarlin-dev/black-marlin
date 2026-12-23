package dev.blackmarlin.locks;

import dev.blackmarlin.redis.Redis;
import dev.blackmarlin.testcontainers.RedisTestResource;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** RedisLocks on Redis in Docker. */
class RedisLocksTest extends LockStoreContract {

    private static Redis redis;

    @BeforeAll
    static void start() {
        String url = new RedisTestResource().start(Containers.config("--marlin.redis.url=redis://placeholder:6379"))
            .get("marlin.redis.url");
        redis = Redis.builder().url(url).prefix("test-" + UUID.randomUUID() + ":").build();
    }

    @AfterAll
    static void stop() {
        redis.close();
    }

    @Override
    LockStore store() {
        return new RedisLocks(redis);
    }
}
