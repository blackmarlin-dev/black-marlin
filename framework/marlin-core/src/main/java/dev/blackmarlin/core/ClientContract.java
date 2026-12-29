package dev.blackmarlin.core;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code GET /_marlin/client.json}: what {@code marlin ts-client --from <url>} writes a client
 * from, so frontend developers need the running app, not the backend's code. It holds the routes,
 * WebSockets, records, enums and unions from the compiled metadata, and nothing else: no config
 * keys, modules or access rules.
 *
 * <p>On in the {@code dev} profile. Elsewhere it's off unless {@code marlin.client.contract.enabled}
 * is true, and then {@code marlin.client.contract.token} is required and asked for as a bearer
 * token, since the contract lists every route.
 */
final class ClientContract {
    static final String PATH = "/_marlin/client.json";
    static final String HEADER = "Marlin-Api";
    private static final String METADATA = "META-INF/marlin/marlin-metadata.json";
    private static final List<String> PARTS = List.of("routes", "sockets", "schemas", "enums", "unions");

    private final Config config;
    private final ClassLoader loader;
    private volatile String body;

    private ClientContract(Config config, ClassLoader loader) {
        this.config = config;
        this.loader = loader;
    }

    /** Adds the route when the contract is on, and fails startup when it's on without a token outside dev. */
    static void register(MarlinApp app, Config config, ClassLoader loader) {
        boolean dev = config.hasProfile("dev");
        if (!config.getBoolean("marlin.client.contract.enabled", dev)) {
            return;
        }
        if (!dev && token(config).isEmpty()) {
            throw new ConfigException("marlin.client.contract.enabled is true, but marlin.client.contract.token isn't set. Set the"
                + " token (MARLIN_CLIENT_CONTRACT_TOKEN, kept as a secret) so only your team can read the contract, or turn the"
                + " contract off.");
        }
        ClientContract contract = new ClientContract(config, loader);
        app.internalRoute(HttpMethod.GET, PATH, contract::serve, "marlin-core#client.contract");
    }

    private static Optional<String> token(Config config) {
        return config.lookup("marlin.client.contract.token").filter(t -> !t.isBlank());
    }

    private void serve(Context ctx) {
        ctx.attribute(Context.QUIET, true);
        Optional<String> token = token(config);
        if (token.isPresent()) {
            String given = ctx.header("Authorization").filter(h -> h.regionMatches(true, 0, "Bearer ", 0, 7))
                .map(h -> h.substring(7).strip()).orElse("");
            if (!MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), token.get().getBytes(StandardCharsets.UTF_8))) {
                ctx.header("WWW-Authenticate", "Bearer");
                throw HttpStatusException.unauthorized("The client contract needs the token in marlin.client.contract.token:"
                    + " marlin ts-client --from <url> --token-env <variable holding it>.");
            }
        }
        ctx.header("Cache-Control", "no-store");
        ctx.bytes(body().getBytes(StandardCharsets.UTF_8), "application/json");
    }

    /** The contract, built once from every metadata file on the classpath: the app's and its libraries'. */
    private String body() {
        String built = body;
        if (built == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("marlin", "client-contract/1");
            out.put("app", config.getString("app.name", "api"));
            config.get("app.version").ifPresent(v -> out.put("version", v));
            List<Object> files = metadata(loader);
            fingerprint(files).ifPresent(f -> out.put("fingerprint", f));
            for (String part : PARTS) {
                out.put(part, part.equals("routes") || part.equals("sockets") ? new ArrayList<>() : new LinkedHashMap<>());
            }
            files.forEach(file -> merge(out, file));
            built = Json.write(out);
            body = built;
        }
        return built;
    }

    /**
     * The fingerprint of the API the client is made from, which the app sends in the
     * {@code Marlin-Api} header: the processor's, or with several metadata files on the classpath,
     * a hash of theirs. Empty for metadata written before fingerprints.
     */
    static Optional<String> fingerprint(ClassLoader loader) {
        return fingerprint(metadata(loader));
    }

    private static Optional<String> fingerprint(List<Object> files) {
        List<String> each = files.stream()
            .map(f -> f instanceof Map<?, ?> m && m.get("fingerprint") instanceof String s ? s : null)
            .filter(java.util.Objects::nonNull)
            .sorted()
            .toList();
        if (each.size() != files.size() || each.isEmpty()) {
            return Optional.empty();
        }
        if (each.size() == 1) {
            return Optional.of(each.getFirst());
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(String.join(",", each).getBytes(StandardCharsets.UTF_8));
            return Optional.of(java.util.HexFormat.of().formatHex(hash, 0, 8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this JDK", e);
        }
    }

    /** Every marlin-metadata.json on the classpath, parsed: the app's and its libraries'. */
    private static List<Object> metadata(ClassLoader loader) {
        List<Object> out = new ArrayList<>();
        try {
            Enumeration<URL> files = loader.getResources(METADATA);
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    out.add(Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + METADATA, e);
        }
        return out;
    }

    /** Sends the fingerprint with every response, errors too, so a client can tell it's out of date. */
    static dev.blackmarlin.core.http.Middleware header(String fingerprint) {
        return (ctx, next) -> {
            ctx.header(HEADER, fingerprint);
            next.run();
        };
    }

    @SuppressWarnings("unchecked")
    private static void merge(Map<String, Object> out, Object metadata) {
        if (!(metadata instanceof Map<?, ?> map)) {
            return;
        }
        for (String part : PARTS) {
            Object value = map.get(part);
            if (value instanceof List<?> list && out.get(part) instanceof List<?> into) {
                ((List<Object>) into).addAll(list);
            } else if (value instanceof Map<?, ?> entries && out.get(part) instanceof Map<?, ?> into) {
                ((Map<Object, Object>) into).putAll(entries);
            }
        }
    }
}
