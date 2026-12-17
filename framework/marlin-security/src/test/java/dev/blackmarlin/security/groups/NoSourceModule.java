package dev.blackmarlin.security.groups;

import dev.blackmarlin.annotations.Module;

/** The same routes without an AccessSource, so the stored ON_CALL group has nobody to ask. */
@Module(controllers = TeamController.class)
public final class NoSourceModule {
}
