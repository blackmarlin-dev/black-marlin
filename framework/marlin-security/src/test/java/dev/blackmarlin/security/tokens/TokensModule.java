package dev.blackmarlin.security.tokens;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.security.JwtAuthenticator;

/** One authenticator, which each test replaces with TestApp's override. */
@Module(controllers = TokensController.class)
public final class TokensModule {

    @Provides
    static Authenticator authenticator() {
        return JwtAuthenticator.builder().secret("placeholder-secret-0123456789-abcdefghij").build();
    }
}
