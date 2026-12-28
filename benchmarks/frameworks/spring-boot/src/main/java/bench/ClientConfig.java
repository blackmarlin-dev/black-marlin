package bench;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/** The clients suite's client, built from the builders Spring Boot configures. */
@Configuration
public class ClientConfig {

    @Bean
    @SuppressWarnings("removal")
    Upstream upstream(RestClient.Builder restClients, RestTemplateBuilder restTemplates, @Value("${upstream.url}") String url) {
        return switch (System.getenv().getOrDefault("VARIANT", "rest-client")) {
            case "http-interface" -> new Upstream.ByInterface(HttpServiceProxyFactory
                .builderFor(RestClientAdapter.create(restClients.baseUrl(url).build()))
                .build()
                .createClient(UpstreamService.class));
            case "rest-template" -> new Upstream.ByRestTemplate(restTemplates.rootUri(url).build());
            default -> new Upstream.ByRestClient(restClients.baseUrl(url).build());
        };
    }
}
