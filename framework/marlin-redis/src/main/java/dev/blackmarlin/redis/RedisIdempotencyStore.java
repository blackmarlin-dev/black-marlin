package dev.blackmarlin.redis;

import dev.blackmarlin.core.http.IdempotencyStore;
import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Where {@code @Idempotent} routes keep responses when the app runs on several instances: a
 * retry that reaches another instance still gets the first response. Providing it is enough;
 * MarlinApp uses a provided {@link IdempotencyStore}. Claims are atomic (a Lua script), keys are
 * hashed, and entries expire with the route's TTL.
 */
public final class RedisIdempotencyStore implements IdempotencyStore {

    private static final String CLAIM = """
        local v = redis.call('GET', KEYS[1])
        if v then return v end
        redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
        return false""";

    private final Redis redis;

    public RedisIdempotencyStore(Redis redis) {
        this.redis = redis;
    }

    @Override
    public Claim claim(String key, String fingerprint, Duration ttl) {
        String entry = Json.write(Map.of("fingerprint", fingerprint));
        Object existing = redis.eval(CLAIM, List.of(redisKey(key)), List.of(entry, Long.toString(Math.max(1, ttl.toMillis()))));
        if (existing == null) {
            return new Claimed();
        }
        Map<?, ?> stored = (Map<?, ?>) Json.parse((String) existing);
        if (!fingerprint.equals(stored.get("fingerprint"))) {
            return new Mismatch();
        }
        Object response = stored.get("response");
        return response == null ? new InProgress() : new Completed(response((Map<?, ?>) response));
    }

    @Override
    public void complete(String key, StoredResponse response, Duration ttl) {
        String k = redisKey(key);
        redis.get(k).ifPresent(current -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("fingerprint", ((Map<?, ?>) Json.parse(current)).get("fingerprint"));
            entry.put("response", Map.of("status", response.status(), "headers", response.headers(),
                "body", Base64.getEncoder().encodeToString(response.body())));
            redis.replace(k, Json.write(entry), ttl.isPositive() ? ttl : Duration.ofMillis(1));
        });
    }

    @Override
    public void release(String key) {
        redis.delete(redisKey(key));
    }

    private static StoredResponse response(Map<?, ?> json) {
        Map<String, String> headers = new LinkedHashMap<>();
        ((Map<?, ?>) json.get("headers")).forEach((name, value) -> headers.put((String) name, (String) value));
        return new StoredResponse(((Number) json.get("status")).intValue(), headers,
            Base64.getDecoder().decode((String) json.get("body")));
    }

    /** Store keys hold the caller and the client's key, so they're hashed to a fixed, safe length. */
    private static String redisKey(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return "idempotency:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
