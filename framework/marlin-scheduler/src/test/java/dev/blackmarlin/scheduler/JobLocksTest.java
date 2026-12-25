package dev.blackmarlin.scheduler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.redis.Redis;
import dev.blackmarlin.testcontainers.RedisTestResource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JobLocksTest {

    // Near now: DatabaseJobLock deletes runs older than a week, so a fixed date fails a week later.
    private static final Instant TICK = Instant.now().truncatedTo(ChronoUnit.HOURS);

    @Test
    void theDatabaseLockLetsOneInstanceClaimARun() throws Exception {
        try (Db db = Db.builder().url("jdbc:h2:mem:locks-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
            .user("sa").password("").build()) {
            String schema = new String(JobLocksTest.class.getResourceAsStream("/dev/blackmarlin/scheduler/marlin_scheduler.sql")
                .readAllBytes(), StandardCharsets.UTF_8);
            db.update(schema.replaceAll("(?m)^--.*$", ""));
            JobLock a = new DatabaseJobLock(db);
            JobLock b = new DatabaseJobLock(db);

            assertTrue(a.claim("reports", TICK, Duration.ofHours(1)));
            assertFalse(b.claim("reports", TICK, Duration.ofHours(1)));
            assertTrue(b.claim("reports", TICK.plusSeconds(3600), Duration.ofHours(1)), "the next run is a new claim");
            assertTrue(b.claim("sync", TICK, Duration.ofHours(1)), "each job claims on its own");
        }
    }

    @Test
    void theRedisLockLetsOneInstanceClaimARun() {
        String url = new RedisTestResource()
            .start(Config.load(Path.of("build/no-config"), new String[] {"--marlin.redis.url=redis://placeholder:6379"},
                Map.of(), JobLocksTest.class.getClassLoader()))
            .get("marlin.redis.url");
        String prefix = "test-" + UUID.randomUUID() + ":";
        try (Redis one = Redis.builder().url(url).prefix(prefix).build(); Redis two = Redis.builder().url(url).prefix(prefix).build()) {
            JobLock a = new RedisJobLock(one);
            JobLock b = new RedisJobLock(two);

            assertTrue(a.claim("reports", TICK, Duration.ofSeconds(30)));
            assertFalse(b.claim("reports", TICK, Duration.ofSeconds(30)));
            assertTrue(b.claim("reports", TICK.plusSeconds(60), Duration.ofSeconds(30)));
            assertTrue(one.jedis().pttl(one.key("jobs:reports:" + TICK.toEpochMilli())) <= 30_000, "the claim expires");
        }
    }
}
