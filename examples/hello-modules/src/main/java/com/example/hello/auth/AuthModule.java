package com.example.hello.auth;

import dev.blackmarlin.annotations.Module;

/** Signs in callers with an API key. Routes say who may call them with @Public, @Authenticated or @Roles. */
@Module(providers = ApiKeyAuthenticator.class)
public final class AuthModule {
}
