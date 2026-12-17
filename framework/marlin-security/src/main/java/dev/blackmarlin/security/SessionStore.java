package dev.blackmarlin.security;

import java.time.Instant;
import java.util.Optional;

/**
 * Where {@link Sessions} keeps sessions. {@link InMemorySessionStore} for one instance and tests;
 * marlin-accounts has {@code DatabaseSessionStore}, and marlin-redis will have one for many
 * instances.
 */
public interface SessionStore {

    void save(Session session);

    /** The session with this id hash, expired or not. */
    Optional<Session> find(String idHash);

    /** Records a request: the new last-seen time and expiry. */
    void touch(String idHash, Instant lastSeenAt, Instant expiresAt);

    void delete(String idHash);

    /** Ends every session of a subject, such as after a password change. Returns how many ended. */
    int deleteAllFor(String subject);
}
