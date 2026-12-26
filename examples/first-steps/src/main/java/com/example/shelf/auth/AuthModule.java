package com.example.shelf.auth;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.security.JwtAuthenticator;

/**
 * Signs callers in from {@code Authorization: Bearer <jwt>} headers. Routes say who may call them
 * with @Public, @Authenticated, @Roles(...) or @Permission(...); this is what checks the token.
 * Added by `marlin add security`.
 */
@Module
public final class AuthModule {

    /**
     * Set one of these in application.yml or .env:
     * auth.jwt-secret (JWT_SECRET) for HS256 tokens this app signs, or auth.issuer-uri
     * (AUTH_ISSUER_URI) and auth.audience (AUTH_AUDIENCE) for tokens from an OIDC identity
     * provider such as Auth0, Keycloak, Entra ID, Cognito or Okta.
     */
    @Provides
    static JwtAuthenticator jwt(Config config) {
        return JwtAuthenticator.builder().fromConfig(config, "auth").build();
    }
}
