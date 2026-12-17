package dev.blackmarlin.security;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Sessions in memory: lost on restart and not shared between instances. Expired ones are dropped as they're found. */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    @Override
    public void save(Session session) {
        sessions.put(session.idHash(), session);
    }

    @Override
    public Optional<Session> find(String idHash) {
        return Optional.ofNullable(sessions.get(idHash));
    }

    @Override
    public void touch(String idHash, Instant lastSeenAt, Instant expiresAt) {
        sessions.computeIfPresent(idHash, (key, s) -> new Session(s.idHash(), s.subject(), s.roles(), s.permissions(),
            s.csrfToken(), s.createdAt(), lastSeenAt, expiresAt));
    }

    @Override
    public void delete(String idHash) {
        sessions.remove(idHash);
    }

    @Override
    public int deleteAllFor(String subject) {
        int before = sessions.size();
        sessions.values().removeIf(s -> s.subject().equals(subject));
        return before - sessions.size();
    }

    /** Drops sessions that expired before {@code now}. */
    public int deleteExpired(Instant now) {
        int before = sessions.size();
        sessions.values().removeIf(s -> !now.isBefore(s.expiresAt()));
        return before - sessions.size();
    }
}
