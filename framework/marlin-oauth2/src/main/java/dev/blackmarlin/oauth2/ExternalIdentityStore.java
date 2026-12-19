package dev.blackmarlin.oauth2;

import java.util.List;
import java.util.Optional;

/**
 * Where provider identities are linked to accounts. {@link DatabaseExternalIdentityStore} for
 * apps, {@link InMemoryExternalIdentityStore} for tests.
 */
public interface ExternalIdentityStore {

    Optional<ExternalIdentity> find(String provider, String subject);

    /** The account's identities, oldest first. */
    List<ExternalIdentity> forAccount(String accountId);

    /**
     * Links the identity, or returns false when the identity is linked already (to any account)
     * or the account already has one at that provider. Atomic, so two sign-ins can't both link.
     */
    boolean link(ExternalIdentity identity);

    /** Removes the account's identity at the provider; false when it had none. */
    boolean unlink(String accountId, String provider);
}
