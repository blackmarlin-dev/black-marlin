package dev.blackmarlin.security.groups;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.access.AccessSource;

@Module(controllers = TeamController.class, providers = DirectorySource.class)
public final class TwoSourcesModule {

    @Provides
    static AccessSource another() {
        return caller -> caller;
    }
}
