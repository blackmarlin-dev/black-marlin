package com.example.shelf.database;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;

/** The app's database, from db.url, db.user and db.password. Import this module to inject Db. */
@Module(exports = Db.class)
public final class DatabaseModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }
}
