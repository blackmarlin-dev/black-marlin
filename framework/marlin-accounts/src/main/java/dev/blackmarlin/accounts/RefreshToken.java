package dev.blackmarlin.accounts;

import java.time.Instant;

/**
 * A stored refresh token: its SHA-256 hash, the sign-in it belongs to ({@code family}), and
 * whether it has been used. Using a token replaces it; using it again revokes the family.
 */
public record RefreshToken(String hash, String family, String accountId, Instant expiresAt, Instant usedAt, boolean revoked,
                           java.util.List<String> amr, Instant authTime) {

    /**
     * @param amr      how the sign-in happened, kept for the access tokens a refresh issues
     * @param authTime when it happened, or null when unknown
     */
    public RefreshToken {
        amr = amr == null ? java.util.List.of() : java.util.List.copyOf(amr);
    }

    public RefreshToken(String hash, String family, String accountId, Instant expiresAt, Instant usedAt, boolean revoked) {
        this(hash, family, accountId, expiresAt, usedAt, revoked, java.util.List.of(), null);
    }
}
