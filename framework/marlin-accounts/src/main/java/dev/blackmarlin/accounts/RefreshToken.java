package dev.blackmarlin.accounts;

import java.time.Instant;

/**
 * A stored refresh token: its SHA-256 hash, the sign-in it belongs to ({@code family}), and
 * whether it has been used. Using a token replaces it; using it again revokes the family.
 */
public record RefreshToken(String hash, String family, String accountId, Instant expiresAt, Instant usedAt, boolean revoked) {
}
