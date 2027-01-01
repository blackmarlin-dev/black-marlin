package dev.blackmarlin.notifications.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.EventChannels;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.notifications.Notifications;

/** What NotificationsModule and DatabaseModule give an app made with `marlin add notifications`. */
@Module(controllers = NotificationsController.class, exports = {Notifications.class, Db.class})
public final class AppModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    @Provides
    static Notifications notifications(Db db, EventChannels live, Config config) {
        return Notifications.builder(db).live(live).fromConfig(config).build();
    }
}
