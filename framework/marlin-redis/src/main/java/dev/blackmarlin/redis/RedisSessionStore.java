package dev.blackmarlin.redis;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.security.Session;
import dev.blackmarlin.security.SessionStore;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Sessions in Redis, for {@code Sessions} (marlin-security): shared by every instance and gone
 * when they expire. Each subject has a set of its session ids, so ending all of them is one call.
 *
 * <pre>{@code
 * Sessions.builder(new RedisSessionStore(redis)).fromConfig(config).build();
 * }</pre>
 */
public final class RedisSessionStore implements SessionStore {

    /** KEYS: session, subject index. ARGV: value, ttl ms, id hash, SET mode (NX/XX). */
    private static final String SAVE = """
        local ok = redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2], ARGV[4])
        if not ok then return 0 end
        redis.call('SADD', KEYS[2], ARGV[3])
        if redis.call('PTTL', KEYS[2]) < tonumber(ARGV[2]) then redis.call('PEXPIRE', KEYS[2], ARGV[2]) end
        return 1""";

    /** KEYS: subject index. ARGV: key prefix for sessions. */
    private static final String DELETE_ALL = """
        local ids = redis.call('SMEMBERS', KEYS[1])
        local n = 0
        for _, id in ipairs(ids) do n = n + redis.call('DEL', ARGV[1] .. id) end
        redis.call('DEL', KEYS[1])
        return n""";

    private final Redis redis;

    public RedisSessionStore(Redis redis) {
        this.redis = redis;
    }

    @Override
    public void save(Session session) {
        write(session, "NX");
    }

    @Override
    public Optional<Session> find(String idHash) {
        return redis.get(sessionKey(idHash)).map(json -> read(idHash, json));
    }

    /** Only updates a session that still exists, so a touch racing a sign-out can't bring it back. */
    @Override
    public void touch(String idHash, Instant lastSeenAt, Instant expiresAt) {
        find(idHash).ifPresent(s -> write(new Session(s.idHash(), s.subject(), s.roles(), s.permissions(), s.csrfToken(),
            s.createdAt(), lastSeenAt, expiresAt, s.amr()), "XX"));
    }

    @Override
    public void delete(String idHash) {
        redis.delete(sessionKey(idHash));
    }

    @Override
    public int deleteAllFor(String subject) {
        Object n = redis.eval(DELETE_ALL, List.of(indexKey(subject)), List.of(redis.key("session:")));
        return ((Long) n).intValue();
    }

    private void write(Session s, String mode) {
        long ttl = s.expiresAt().toEpochMilli() - Instant.now().toEpochMilli();
        if (ttl <= 0) {
            return;
        }
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("subject", s.subject());
        json.put("roles", List.copyOf(s.roles()));
        json.put("permissions", List.copyOf(s.permissions()));
        json.put("csrf", s.csrfToken());
        json.put("created", s.createdAt().toEpochMilli());
        json.put("lastSeen", s.lastSeenAt().toEpochMilli());
        json.put("expires", s.expiresAt().toEpochMilli());
        json.put("amr", s.amr());
        redis.eval(SAVE, List.of(sessionKey(s.idHash()), indexKey(s.subject())),
            List.of(Json.write(json), Long.toString(ttl), s.idHash(), mode));
    }

    private static Session read(String idHash, String text) {
        Map<?, ?> json = (Map<?, ?>) Json.parse(text);
        return new Session(idHash, (String) json.get("subject"), names(json.get("roles")), names(json.get("permissions")),
            (String) json.get("csrf"), instant(json.get("created")), instant(json.get("lastSeen")), instant(json.get("expires")),
            json.get("amr") instanceof List<?> amr ? amr.stream().map(String::valueOf).toList() : List.of());
    }

    private static Set<String> names(Object list) {
        Set<String> out = new HashSet<>();
        ((List<?>) list).forEach(n -> out.add((String) n));
        return out;
    }

    private static Instant instant(Object millis) {
        return Instant.ofEpochMilli(((Number) millis).longValue());
    }

    private static String sessionKey(String idHash) {
        return "session:" + idHash;
    }

    private static String indexKey(String subject) {
        return "sessions-of:" + subject;
    }
}
