package dev.blackmarlin.security.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.security.JwtAuthenticator;

@Module(controllers = OrdersController.class, providers = {OrderBook.class, OwnsOrder.class})
public final class OrdersModule {

    public static final String SECRET = "test-only-secret-0123456789-abcdefghij";

    @Provides
    static JwtAuthenticator jwt() {
        return JwtAuthenticator.builder().secret(SECRET).issuer("https://id.test").audience("orders-api")
            .permissionsClaim("scope").build();
    }
}
