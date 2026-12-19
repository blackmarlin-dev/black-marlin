package dev.blackmarlin.consul;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The few calls marlin-consul makes to a Consul agent's HTTP API: register, deregister, and the
 * healthy instances of a service. Settings under {@code marlin.consul}: {@code url}, {@code token},
 * {@code datacenter} and {@code timeout}.
 */
final class Consul {

    static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final URI url;
    private final Optional<String> token;
    private final Optional<String> datacenter;
    private final Duration timeout;
    private final HttpClient http;

    Consul(URI url, Optional<String> token, Optional<String> datacenter, Duration timeout) {
        this.url = url;
        this.token = token;
        this.datacenter = datacenter;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** The agent {@code marlin.consul.url} names, or none when it isn't set. */
    static Optional<Consul> fromConfig(Config config) {
        Optional<String> url = config.get("marlin.consul.url").map(String::strip).filter(s -> !s.isEmpty());
        if (url.isEmpty()) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = URI.create(url.get().endsWith("/") ? url.get().substring(0, url.get().length() - 1) : url.get());
        } catch (IllegalArgumentException e) {
            throw new ConfigException("marlin.consul.url is " + url.get() + ", which isn't a URL. Set it to the Consul agent,"
                + " such as http://localhost:8500.");
        }
        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
            throw new ConfigException("marlin.consul.url is " + url.get() + ". Set it to the agent's http:// or https://"
                + " address, such as http://localhost:8500.");
        }
        return Optional.of(new Consul(uri,
            config.get("marlin.consul.token").filter(s -> !s.isBlank()),
            config.get("marlin.consul.datacenter").filter(s -> !s.isBlank()),
            config.getDuration("marlin.consul.timeout", TIMEOUT)));
    }

    URI url() {
        return url;
    }

    /** The instances of {@code service} whose checks all pass, as Consul's health API lists them. */
    List<Map<String, Object>> healthy(String service) {
        String query = "?passing=true" + datacenter.map(dc -> "&dc=" + encode(dc)).orElse("");
        String body = send("GET", "/v1/health/service/" + encode(service) + query, null);
        if (!(Json.parse(body) instanceof List<?> entries)) {
            throw new IllegalStateException("Consul at " + url + " answered the health of " + service + " with something other"
                + " than a list. Check that marlin.consul.url points at a Consul agent.");
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) entries;
        return list;
    }

    void register(Map<String, Object> registration) {
        send("PUT", "/v1/agent/service/register", Json.write(registration));
    }

    void deregister(String id) {
        send("PUT", "/v1/agent/service/deregister/" + encode(id), null);
    }

    private String send(String method, String path, String json) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url + path)).timeout(timeout)
            .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) {
            request.header("Content-Type", "application/json");
        }
        token.ifPresent(t -> request.header("X-Consul-Token", t));
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException("Consul at " + url + " didn't answer (" + e.getClass().getSimpleName()
                + (e.getMessage() == null ? "" : ": " + e.getMessage()) + "). Check that it's running and that"
                + " marlin.consul.url points at it.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling Consul at " + url, e);
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            throw new IllegalStateException("Consul at " + url + " refused " + method + " " + path.replaceFirst("\\?.*", "")
                + " (" + status + "). Set marlin.consul.token to a token whose policy allows it.");
        }
        if (status / 100 != 2) {
            String text = response.body() == null ? "" : response.body().strip();
            throw new IllegalStateException("Consul at " + url + " answered " + method + " " + path.replaceFirst("\\?.*", "")
                + " with " + status + (text.isEmpty() ? "" : ": " + (text.length() > 200 ? text.substring(0, 200) + "…" : text)));
        }
        return response.body();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
