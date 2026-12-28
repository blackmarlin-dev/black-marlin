package dev.blackmarlin.gateway;

import java.util.Set;

/**
 * Java that runs on gateway routes before the request goes upstream (ADR 0066): add or remove
 * headers, rewrite the path, or answer without calling the upstream. Register one as a provider of
 * a module; the gateway finds it there, with no scanning.
 *
 * <pre>{@code
 * @Injectable
 * public class TenantHeader implements GatewayFilter {
 *     @Override
 *     public void handle(GatewayExchange exchange, Next next) throws Exception {
 *         exchange.header("X-Tenant", exchange.context().header("Host").orElse(""));
 *         next.run();
 *     }
 * }
 * }</pre>
 */
public interface GatewayFilter {

    /** Continues to the next filter, then the upstream. */
    @FunctionalInterface
    interface Next {
        void run() throws Exception;
    }

    /**
     * Runs before the upstream call. Call {@code next.run()} to continue; return without calling it
     * to answer here, after setting a response on {@code exchange.context()}.
     */
    void handle(GatewayExchange exchange, Next next) throws Exception;

    /** The routes it runs on, by name under {@code marlin.gateway.routes}; empty for every route. */
    default Set<String> routes() {
        return Set.of();
    }

    /** Lower runs first. Default 0. */
    default int order() {
        return 0;
    }
}
