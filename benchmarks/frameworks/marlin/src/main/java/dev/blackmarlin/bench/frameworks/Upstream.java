package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.client.Http;

/**
 * The clients suite's calls (ADR 0088), through one of marlin-client's two styles: {@link Http}
 * by hand, or the generated {@link UpstreamClient}. The VARIANT the suite starts the app with
 * picks one.
 */
public interface Upstream {

    BenchController.Message json();

    BenchController.Order order(BenchController.CreateOrder order);

    /** {@code Http} by hand, as "Calls by hand" in the HTTP client guide writes it. */
    record ByHand(Http http) implements Upstream {

        @Override
        public BenchController.Message json() {
            return http.get("/json").json(BenchController.Message.class);
        }

        @Override
        public BenchController.Order order(BenchController.CreateOrder order) {
            return http.post("/orders").body(order).json(BenchController.Order.class);
        }
    }

    /** The @HttpClient interface. */
    record Declared(UpstreamClient client) implements Upstream {

        @Override
        public BenchController.Message json() {
            return client.json();
        }

        @Override
        public BenchController.Order order(BenchController.CreateOrder order) {
            return client.order(order);
        }
    }
}
