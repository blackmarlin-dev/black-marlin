package dev.blackmarlin.accounts;

import java.time.Instant;
import java.util.Optional;

/** Where {@link Accounts} keeps refresh tokens, by hash. */
public interface RefreshTokenStore {

    void save(RefreshToken token);

    Optional<RefreshToken> find(String hash);

    /**
     * Marks the token used, only if it wasn't already. Must be atomic: of two requests with the
     * same token, exactly one gets true, so a stolen token can't be used alongside the real one.
     */
    boolean markUsed(String hash, Instant at);

    void revokeFamily(String family);

    /** Revokes every token of the account, such as after a password change. */
    void revokeAll(String accountId);
}
