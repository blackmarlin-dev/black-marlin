package dev.blackmarlin.security;

import dev.blackmarlin.core.access.Principal;
import java.time.Instant;
import java.util.Objects;

/**
 * A stored API key: its hash, never the key itself, and the caller it signs in.
 *
 * @param hash      {@code sha256:<hex>}, from {@link ApiKeys#hash(String)}
 * @param principal who the key signs in, with their roles and permissions
 * @param expiresAt when the key stops working, or null for never
 */
public record ApiKey(String hash, Principal principal, Instant expiresAt) {

    public ApiKey {
        ApiKeys.requireHash(hash);
        Objects.requireNonNull(principal, "principal");
    }

    public ApiKey(String hash, Principal principal) {
        this(hash, principal, null);
    }
}
