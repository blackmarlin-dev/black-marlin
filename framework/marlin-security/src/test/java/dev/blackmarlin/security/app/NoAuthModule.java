package dev.blackmarlin.security.app;

import dev.blackmarlin.annotations.Module;

/** A protected route and no Authenticator: a real app refuses to start. */
@Module(controllers = NoAuthController.class)
public final class NoAuthModule {
}
