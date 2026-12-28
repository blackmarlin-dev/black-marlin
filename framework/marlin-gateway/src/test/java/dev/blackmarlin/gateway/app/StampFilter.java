package dev.blackmarlin.gateway.app;

import dev.blackmarlin.gateway.GatewayExchange;
import dev.blackmarlin.gateway.GatewayFilter;
import java.util.Set;

/** Stamps requests to the orders route, and answers itself for a path the upstream never sees. */
public final class StampFilter implements GatewayFilter {

    @Override
    public void handle(GatewayExchange exchange, Next next) throws Exception {
        if (exchange.path().endsWith("/blocked")) {
            exchange.context().status(418).text("blocked at the gateway");
            return;
        }
        exchange.header("X-Stamp", exchange.route());
        next.run();
    }

    @Override
    public Set<String> routes() {
        return Set.of("orders");
    }
}
