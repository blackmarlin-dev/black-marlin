package bench;

import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

/**
 * The clients suite's calls (ADR 0088), through one of Spring's clients: RestClient, an HTTP
 * interface or RestTemplate. The VARIANT the suite starts the app with picks one.
 */
public interface Upstream {

    BenchController.Message json();

    BenchController.Order order(BenchController.CreateOrder order);

    record ByRestClient(RestClient client) implements Upstream {

        @Override
        public BenchController.Message json() {
            return client.get().uri("/json").retrieve().body(BenchController.Message.class);
        }

        @Override
        public BenchController.Order order(BenchController.CreateOrder order) {
            return client.post().uri("/orders").body(order).retrieve().body(BenchController.Order.class);
        }
    }

    record ByInterface(UpstreamService service) implements Upstream {

        @Override
        public BenchController.Message json() {
            return service.json();
        }

        @Override
        public BenchController.Order order(BenchController.CreateOrder order) {
            return service.order(order);
        }
    }

    /** RestTemplate is deprecated for removal in Spring Framework 7; many apps still call it. */
    @SuppressWarnings("removal")
    record ByRestTemplate(RestTemplate template) implements Upstream {

        @Override
        public BenchController.Message json() {
            return template.getForObject("/json", BenchController.Message.class);
        }

        @Override
        public BenchController.Order order(BenchController.CreateOrder order) {
            return template.postForObject("/orders", order, BenchController.Order.class);
        }
    }
}
