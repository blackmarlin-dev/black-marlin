package dev.blackmarlin.consul;

import dev.blackmarlin.client.ServiceResolver;
import dev.blackmarlin.core.config.Config;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Finds a service's instances in Consul: those whose health checks all pass. Clients configured
 * with {@code marlin.clients.<name>.service} use it when {@code marlin.consul.url} is set, and ask
 * again every {@code marlin.discovery.refresh} (30s), keeping the last list if Consul is down.
 *
 * <p>An instance's address is its service address, or its node's when that's empty; its scheme is
 * the {@code scheme} entry of its metadata, {@code http} when there's none.
 */
public final class ConsulResolver implements ServiceResolver {

    private final Consul consul;

    ConsulResolver(Consul consul) {
        this.consul = consul;
    }

    /**
     * A resolver for the agent {@code marlin.consul.url} names, or none when it isn't set.
     *
     * @param config the app's config
     * @return the resolver, or empty
     */
    public static Optional<ConsulResolver> fromConfig(Config config) {
        return Consul.fromConfig(config).map(ConsulResolver::new);
    }

    @Override
    public List<URI> instances(String service) {
        List<URI> found = new ArrayList<>();
        for (Map<String, Object> entry : consul.healthy(service)) {
            Map<?, ?> svc = entry.get("Service") instanceof Map<?, ?> m ? m : Map.of();
            Map<?, ?> node = entry.get("Node") instanceof Map<?, ?> m ? m : Map.of();
            String address = text(svc.get("Address"));
            if (address.isEmpty()) {
                address = text(node.get("Address"));
            }
            if (address.isEmpty() || !(svc.get("Port") instanceof Number port) || port.intValue() <= 0) {
                continue;
            }
            Map<?, ?> meta = svc.get("Meta") instanceof Map<?, ?> m ? m : Map.of();
            String scheme = text(meta.get("scheme"));
            String host = address.contains(":") && !address.startsWith("[") ? "[" + address + "]" : address;
            found.add(URI.create((scheme.isEmpty() ? "http" : scheme) + "://" + host + ":" + port.intValue()));
        }
        return found;
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString().strip();
    }

    /** Listed in META-INF/services, so clients find Consul when {@code marlin.consul.url} is set. */
    public static final class Factory implements ServiceResolver.Factory {

        /** Called by {@link java.util.ServiceLoader}. */
        public Factory() {
        }

        @Override
        public Optional<ServiceResolver> create(Config config) {
            return fromConfig(config).map(r -> r);
        }
    }
}
