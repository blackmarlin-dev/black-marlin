package dev.blackmarlin.client;

import dev.blackmarlin.core.config.Config;
import java.net.URI;
import java.util.List;
import java.util.Optional;

/**
 * Turns a service's name into the addresses of its instances, for a client configured with
 * {@code marlin.clients.<name>.service}. The client asks again every
 * {@code marlin.discovery.refresh} (30s) and keeps the last answer when asking fails.
 *
 * <p>A client finds its resolver in this order: a list in {@code marlin.discovery.services.<name>};
 * a {@link Factory} on the classpath that returns one, such as marlin-consul's; Kubernetes, where
 * the name is the Service's DNS name. Call {@link Http.Builder#service(String, ServiceResolver)} to
 * give one directly.
 */
@FunctionalInterface
public interface ServiceResolver {

    /**
     * The instances to call now, each a base URL such as {@code http://10.0.0.5:8080}.
     *
     * @throws RuntimeException when the registry can't be asked; the client keeps the last list
     */
    List<URI> instances(String service);

    /**
     * Makes a resolver from the app's config, or none when its settings are absent. Listed in
     * {@code META-INF/services/dev.blackmarlin.client.ServiceResolver$Factory}, like a feature.
     */
    interface Factory {

        Optional<ServiceResolver> create(Config config);
    }
}
