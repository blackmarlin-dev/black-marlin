package dev.blackmarlin.redis;

import dev.blackmarlin.core.http.RateLimitStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/**
 * Counts {@code @RateLimit} requests in Redis, so every instance shares one count per caller.
 * Providing it is enough; MarlinApp uses a provided {@link RateLimitStore}. Each count is one
 * key per window, incremented atomically and expiring after two windows; keys are hashed, and
 * a hash tag keeps a caller's windows in one Redis Cluster slot.
 *
 * <p>Windows follow this instance's clock, so keep the instances' clocks in sync (NTP).
 */
public final class RedisRateLimitStore implements RateLimitStore {

    private static final String HIT = """
        local n = redis.call('INCR', KEYS[1])
        if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
        local previous = redis.call('GET', KEYS[2])
        return {n, tonumber(previous) or 0}""";

    private final Redis redis;
    private final Clock clock;

    public RedisRateLimitStore(Redis redis) {
        this(redis, Clock.systemUTC());
    }

    /**
     * A store with its own clock, for tests.
     *
     * @param redis the connection
     * @param clock the time source
     */
    public RedisRateLimitStore(Redis redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    @Override
    public Counts hit(String key, Duration window) {
        long now = clock.millis();
        long length = window.toMillis();
        long index = Math.floorDiv(now, length);
        String base = "ratelimit:{" + sha256(key) + "}:" + length + ":";
        List<?> counts = (List<?>) redis.eval(HIT, List.of(base + index, base + (index - 1)),
            List.of(Long.toString(2 * length)));
        return new Counts((Long) counts.get(0), (Long) counts.get(1), Duration.ofMillis(now - index * length));
    }

    private static String sha256(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this JVM", e);
        }
    }
}
