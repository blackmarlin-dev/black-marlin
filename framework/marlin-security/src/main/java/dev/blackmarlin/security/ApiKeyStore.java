package dev.blackmarlin.security;

import java.util.Optional;

/**
 * Looks up API keys by hash, for {@link ApiKeyAuthenticator}. Keep keys in a database by
 * implementing this; store only the hash ({@link ApiKeys#hash(String)}).
 */
@FunctionalInterface
public interface ApiKeyStore {

    /** The key with this hash, if there is one. */
    Optional<ApiKey> find(String hash) throws Exception;
}
