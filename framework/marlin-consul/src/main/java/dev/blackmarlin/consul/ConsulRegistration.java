package dev.blackmarlin.consul;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * This instance's entry in Consul: added once the server listens, removed as shutdown starts so
 * callers stop picking it before the drain delay ends. Consul calls {@code /health/ready} to know
 * it's healthy, and drops an instance whose check has failed for
 * {@code marlin.consul.check.deregister-after} (1 minute), so one that crashed doesn't linger.
 */
final class ConsulRegistration {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.consul");

    static final Duration CHECK_INTERVAL = Duration.ofSeconds(10);
    static final Duration CHECK_TIMEOUT = Duration.ofSeconds(5);
    static final Duration DEREGISTER_AFTER = Duration.ofMinutes(1);

    private final Consul consul;
    private final Config config;
    private final String service;
    private volatile String id;

    ConsulRegistration(Consul consul, Config config) {
        this.consul = consul;
        this.config = config;
        this.service = config.get("marlin.consul.service").or(() -> config.get("app.name")).map(String::strip)
            .filter(s -> !s.isEmpty())
            .orElseThrow(() -> new ConfigException("marlin-consul registers this app under app.name, which isn't set. Set"
                + " app.name in marlin.yml (or marlin.consul.service), or marlin.consul.register: false to only look"
                + " services up."));
    }

    String service() {
        return service;
    }

    /** What's sent to Consul for an instance listening on {@code port}. */
    Map<String, Object> entry(int port) {
        String address = config.get("marlin.consul.address").map(String::strip).filter(s -> !s.isEmpty())
            .orElseGet(ConsulRegistration::localAddress);
        String scheme = config.getString("marlin.consul.scheme", "http");
        String host = address.contains(":") && !address.startsWith("[") ? "[" + address + "]" : address;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ID", config.get("marlin.consul.instance-id").filter(s -> !s.isBlank())
            .orElse(service + "-" + address.replace(':', '.') + "-" + port));
        entry.put("Name", service);
        entry.put("Address", address);
        entry.put("Port", port);
        List<String> tags = config.getList("marlin.consul.tags");
        if (!tags.isEmpty()) {
            entry.put("Tags", tags);
        }
        entry.put("Meta", Map.of("scheme", scheme));
        if (config.getBoolean("marlin.consul.check.enabled", true)) {
            Map<String, Object> check = new LinkedHashMap<>();
            check.put("HTTP", scheme + "://" + host + ":" + port + "/health/ready");
            check.put("Interval", go(config.getDuration("marlin.consul.check.interval", CHECK_INTERVAL)));
            check.put("Timeout", go(config.getDuration("marlin.consul.check.timeout", CHECK_TIMEOUT)));
            check.put("DeregisterCriticalServiceAfter", go(config.getDuration("marlin.consul.check.deregister-after",
                DEREGISTER_AFTER)));
            entry.put("Check", check);
        }
        return entry;
    }

    void register(int port) {
        Map<String, Object> entry = entry(port);
        try {
            consul.register(entry);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Couldn't register " + service + " in Consul: " + e.getMessage()
                + " Or set marlin.consul.register: false to start without registering.", e);
        }
        id = (String) entry.get("ID");
        LOG.log(System.Logger.Level.INFO, "Registered " + service + " in Consul at " + consul.url() + " as " + id
            + " (" + entry.get("Address") + ":" + port + ")");
    }

    void deregister() {
        String registered = id;
        if (registered == null) {
            return;
        }
        try {
            consul.deregister(registered);
            id = null;
            LOG.log(System.Logger.Level.INFO, "Removed " + registered + " from Consul");
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Couldn't remove " + registered + " from Consul: " + e.getMessage()
                + " Consul removes it once its check has failed for marlin.consul.check.deregister-after.");
        }
    }

    /** A duration as Consul reads it, such as {@code 10000ms}. */
    static String go(Duration d) {
        return d.toMillis() + "ms";
    }

    private static String localAddress() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException e) {
            throw new ConfigException("marlin-consul couldn't find this machine's address (" + e.getMessage() + "). Set"
                + " marlin.consul.address to the address other services reach this app at, such as the pod IP.");
        }
    }
}
