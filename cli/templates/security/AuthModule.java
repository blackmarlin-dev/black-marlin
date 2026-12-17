package {{basePkg}}.auth;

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

    @Provides
    static JwtAuthenticator jwt(Config config) {
        return JwtAuthenticator.builder()
            .secret(config.require("auth.jwt-secret"))
            // Accept only tokens from your identity provider, meant for this API:
            // .issuer("https://id.example.com")
            // .audience("{{name}}")
            .build();
    }
}
