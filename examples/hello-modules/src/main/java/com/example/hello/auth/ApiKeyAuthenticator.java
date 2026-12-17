package com.example.hello.auth;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/**
 * Signs in callers that send the {@code X-Api-Key} header matching {@code app.api-key} (set API_KEY
 * in .env). They get the role {@code SERVICE}. Requests without the header are left to other
 * authenticators.
 */
@Injectable
public class ApiKeyAuthenticator implements Authenticator {

    private final byte[] expected;

    public ApiKeyAuthenticator(Config config) {
        this.expected = config.require("app.api-key").getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Optional<Principal> authenticate(Context ctx) {
        Optional<String> given = ctx.header("X-Api-Key");
        if (given.isEmpty()) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(expected, given.get().getBytes(StandardCharsets.UTF_8))) {
            throw HttpStatusException.unauthorized("Invalid X-Api-Key.");
        }
        return Optional.of(Principal.of("api-key", "SERVICE"));
    }

    @Override
    public String hint() {
        return "send an X-Api-Key header";
    }

    @Override
    public java.util.Map<String, java.util.Map<String, Object>> openApiSchemes() {
        return java.util.Map.of("apiKey", java.util.Map.of("type", "apiKey", "in", "header", "name", "X-Api-Key"));
    }
}
