package dev.blackmarlin.queue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.redis.Redis;
import dev.blackmarlin.testcontainers.RedisTestResource;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** The contract on Redis in Docker. */
class RedisQueueStoreTest extends QueueStoreContract {

    static Redis redis;

    @BeforeAll
    static void redis() {
        String url = new RedisTestResource()
            .start(Config.load(Path.of("build/no-config"), new String[] {"--marlin.redis.url=redis://placeholder:6379"},
                Map.of(), RedisQueueStoreTest.class.getClassLoader()))
            .get("marlin.redis.url");
        redis = Redis.builder().url(url).prefix("test-" + UUID.randomUUID() + ":").build();
    }

    @AfterAll
    static void close() {
        redis.close();
    }

    @Override
    QueueStore store() {
        return new RedisQueueStore(redis);
    }
}
