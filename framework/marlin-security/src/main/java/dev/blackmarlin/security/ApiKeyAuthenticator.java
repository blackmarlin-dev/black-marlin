package dev.blackmarlin.security;

import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Signs callers in from an API key header ({@code X-Api-Key} by default). Keys are looked up by
 * their SHA-256 hash, so the app never stores a usable key. Requests without the header are left
 * to other authenticators; a key that's unknown or expired gets 401.
 *
 * <pre>{@code
 * @Provides
 * static ApiKeyAuthenticator apiKeys(Config config) {
 *     return ApiKeyAuthenticator.builder()
 *         .key(config.require("auth.billing-key-hash"), Principal.of("billing-service", "SERVICE"))
 *         .build();
 * }
 * }</pre>
 *
 * <p>For keys issued at runtime, pass an {@link ApiKeyStore} that reads them from the database.
 */
public final class ApiKeyAuthenticator implements Authenticator {

    private final String header;
    private final Map<String, ApiKey> keys;
    private final ApiKeyStore store;
    private final Clock clock;

    private ApiKeyAuthenticator(Builder b) {
        this.header = b.header;
        this.keys = Map.copyOf(b.keys);
        this.store = b.store;
        this.clock = b.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public Optional<Principal> authenticate(Context ctx) throws Exception {
        Optional<String> sent = ctx.header(header).map(String::strip).filter(v -> !v.isEmpty());
        if (sent.isEmpty()) {
            return Optional.empty();
        }
        String hash = ApiKeys.hash(sent.get());
        ApiKey key = keys.get(hash);
        if (key == null && store != null) {
            key = store.find(hash).orElse(null);
        }
        if (key == null) {
            throw HttpStatusException.unauthorized("Invalid " + header + ".");
        }
        if (key.expiresAt() != null && !clock.instant().isBefore(key.expiresAt())) {
            throw HttpStatusException.unauthorized("This " + header + " expired. Ask for a new key.");
        }
        return Optional.of(key.principal());
    }

    @Override
    public String challenge() {
        return null;
    }

    @Override
    public String hint() {
        return "send an " + header + " header";
    }

    @Override
    public Map<String, Map<String, Object>> openApiSchemes() {
        return Map.of("apiKey", Map.of("type", "apiKey", "in", "header", "name", header));
    }

    public static final class Builder {
        private String header = "X-Api-Key";
        private final Map<String, ApiKey> keys = new HashMap<>();
        private ApiKeyStore store;
        private Clock clock = Clock.systemUTC();

        private Builder() {
        }

        /** The header that carries the key. Default {@code X-Api-Key}. */
        public Builder header(String name) {
            this.header = Objects.requireNonNull(name);
            return this;
        }

        /** A key known in code or config, by its hash ({@code sha256:...}). */
        public Builder key(String hash, Principal principal) {
            return key(new ApiKey(hash, principal));
        }

        public Builder key(ApiKey key) {
            if (keys.putIfAbsent(key.hash(), key) != null) {
                throw new IllegalArgumentException("Two API keys have the hash " + key.hash() + ". Give each caller its own key.");
            }
            return this;
        }

        /** Where to look up keys not given with {@link #key}, such as a database table of issued keys. */
        public Builder store(ApiKeyStore store) {
            this.store = store;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        public ApiKeyAuthenticator build() {
            if (keys.isEmpty() && store == null) {
                throw new IllegalStateException("ApiKeyAuthenticator has no keys. Add key(hash, principal) with a hash from"
                    + " ApiKeys.hash(key), or store(...) to look keys up in a database.");
            }
            return new ApiKeyAuthenticator(this);
        }
    }
}
