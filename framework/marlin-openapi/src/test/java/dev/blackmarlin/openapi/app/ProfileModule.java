package dev.blackmarlin.openapi.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Module;

/** A root module whose @Authenticated is the default for routes without a rule (ADR 0034). */
@Authenticated
@Module(controllers = Profile.class)
public final class ProfileModule {
}
