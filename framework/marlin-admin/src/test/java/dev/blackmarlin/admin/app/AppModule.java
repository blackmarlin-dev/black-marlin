package dev.blackmarlin.admin.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;

/** What DatabaseModule and AdminModule give an app made with `marlin add admin` and `marlin g admin`. */
@Module(providers = {Tickets.class, Refunds.class, Reviews.class},
        controllers = {TicketAdmin.class, RefundAdmin.class, FlaggedReviewsAdmin.class})
public final class AppModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    @Provides
    static Tenants tenants() {
        return Tenants.fromClaim("tenant");
    }
}
