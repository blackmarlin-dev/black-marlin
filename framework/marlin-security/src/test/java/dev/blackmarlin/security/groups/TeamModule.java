package dev.blackmarlin.security.groups;

import dev.blackmarlin.annotations.Module;

@Module(controllers = TeamController.class, providers = DirectorySource.class)
public final class TeamModule {
}
