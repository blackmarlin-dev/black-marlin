package com.example.hello.auth;

import dev.blackmarlin.annotations.Module;

/** Shares the API key guard with modules that import it. */
@Module(providers = ApiKeyGuard.class, exports = ApiKeyGuard.class)
public final class AuthModule {
}
