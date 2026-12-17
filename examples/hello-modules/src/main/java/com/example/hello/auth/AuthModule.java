package com.example.hello.auth;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.security.ApiKeyAuthenticator;

/**
 * Signs in callers that send an {@code X-Api-Key} header. The app keeps only the key's hash
 * ({@code app.api-key-hash}), so a leaked config file doesn't leak the key. Callers get the role
 * {@code SERVICE}. Routes say who may call them with @Public, @Authenticated or @Roles.
 */
@Module
public final class AuthModule {

    @Provides
    static ApiKeyAuthenticator apiKeys(Config config) {
        return ApiKeyAuthenticator.builder()
            .key(config.require("app.api-key-hash"), Principal.of("api-key", "SERVICE"))
            .build();
    }
}
