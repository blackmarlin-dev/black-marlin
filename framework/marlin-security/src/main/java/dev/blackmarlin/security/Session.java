package dev.blackmarlin.security;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * A stored session. The cookie holds a random id; the store keeps only its hash.
 *
 * @param idHash      {@code sha256:<hex>} of the cookie's value
 * @param subject     who signed in
 * @param roles       their roles when they signed in
 * @param permissions their permissions when they signed in
 * @param csrfToken   what requests that change things must send in {@code X-CSRF-Token}
 * @param createdAt   when they signed in
 * @param lastSeenAt  their last request, give or take a minute
 * @param expiresAt   when the session ends: idle timeout after the last request, capped by the absolute timeout
 * @param amr         how they signed in, as the {@code amr} claim says it: {@code pwd}, and {@code mfa} after a
 *                    second factor; {@code createdAt} is the {@code auth_time}
 */
public record Session(String idHash, String subject, Set<String> roles, Set<String> permissions, String csrfToken,
                      Instant createdAt, Instant lastSeenAt, Instant expiresAt, java.util.List<String> amr) {

    public Session(String idHash, String subject, Set<String> roles, Set<String> permissions, String csrfToken,
                   Instant createdAt, Instant lastSeenAt, Instant expiresAt) {
        this(idHash, subject, roles, permissions, csrfToken, createdAt, lastSeenAt, expiresAt, java.util.List.of());
    }

    public Session {
        ApiKeys.requireHash(idHash);
        Objects.requireNonNull(subject, "subject");
        roles = Set.copyOf(roles);
        permissions = Set.copyOf(permissions);
        Objects.requireNonNull(csrfToken, "csrfToken");
        amr = amr == null ? java.util.List.of() : java.util.List.copyOf(amr);
    }

    @Override
    public String toString() {
        return "Session[subject=" + subject + ", expiresAt=" + expiresAt + "]";     // keep the CSRF token out of logs
    }
}
