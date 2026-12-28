package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Lets browsers on other origins call the API. Answers preflight requests itself, before routing
 * and access checks, and adds the CORS headers to the other responses, errors included.
 *
 * <p>Apps turn it on with {@code marlin.cors.origins} in application.yml; MarlinApp installs it
 * first. Express-style apps can also {@code use(Cors.builder()...build())}.
 *
 * <pre>{@code
 * marlin:
 *   cors:
 *     origins: [https://app.example.com, "https://*.preview.example.com"]
 *     credentials: true        # cookies; needs listed origins
 * }</pre>
 */
public final class Cors implements Middleware {

    private static final Pattern ORIGIN = Pattern.compile("(https?)://(\\*\\.)?([a-z0-9-]+(\\.[a-z0-9-]+)*)(:\\d{1,5})?");
    private static final List<String> DEFAULT_METHODS = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
    private static final List<String> DEFAULT_HEADERS =
        // X-Device-Id and X-Marlin-Device: the TypeScript client's device headers (ADR 0059).
        List.of("Content-Type", "Authorization", "Idempotency-Key", "X-CSRF-Token", "X-Request-Id", "X-Device-Id", "X-Marlin-Device");
    /** The API fingerprint, which the TypeScript client reads to tell it's out of date: always exposed. */
    private static final String MARLIN_API = "Marlin-Api";
    private static final List<String> DEFAULT_EXPOSED = List.of("X-Request-Id", "Location", "Retry-After",
        "RateLimit-Limit", "RateLimit-Remaining", "RateLimit-Reset", "Idempotent-Replayed", "WWW-Authenticate");

    /**
     * {@code https://*.example.com}: one label under example.com, such as {@code acme.example.com},
     * over that scheme and port. Not {@code a.b.example.com}, and never {@code evilexample.com}.
     */
    private record Wildcard(String scheme, String suffix, String port) {
        boolean matches(String origin) {
            var m = ORIGIN.matcher(origin);
            if (!m.matches() || m.group(2) != null || !m.group(1).equals(scheme) || !java.util.Objects.equals(m.group(5), port)) {
                return false;
            }
            String host = m.group(3);
            int label = host.length() - suffix.length() - 1;
            return label > 0 && host.endsWith("." + suffix) && host.lastIndexOf('.', label - 1) < 0;
        }
    }

    private final boolean anyOrigin;
    private final Set<String> origins;
    private final List<Wildcard> wildcards;
    private final String methods;
    private final String headers;
    private final String exposed;
    private final boolean credentials;
    private final String maxAge;

    private Cors(Builder b, boolean anyOrigin, Set<String> origins, List<Wildcard> wildcards) {
        this.anyOrigin = anyOrigin;
        this.origins = origins;
        this.wildcards = wildcards;
        this.methods = String.join(", ", b.methods);
        this.headers = String.join(", ", b.headers);
        Set<String> exposed = new LinkedHashSet<>(b.exposed);
        exposed.add(MARLIN_API);
        this.exposed = String.join(", ", exposed);
        this.credentials = b.credentials;
        this.maxAge = Long.toString(b.maxAge.toSeconds());
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * CORS from {@code marlin.cors.*}, or empty when {@code marlin.cors.origins} isn't set:
     * {@code origins}, {@code methods}, {@code headers}, {@code expose-headers} (lists or
     * comma-separated), {@code credentials} and {@code max-age}.
     */
    public static Optional<Cors> fromConfig(Config config) {
        List<String> origins = config.getList("marlin.cors.origins");
        if (origins.isEmpty()) {
            return Optional.empty();
        }
        Builder b = builder().allowOrigins(origins.toArray(String[]::new))
            .allowCredentials(config.getBoolean("marlin.cors.credentials", false))
            .maxAge(config.getDuration("marlin.cors.max-age", Duration.ofMinutes(10)));
        List<String> methods = config.getList("marlin.cors.methods");
        if (!methods.isEmpty()) {
            b.allowMethods(methods.toArray(String[]::new));
        }
        List<String> headers = config.getList("marlin.cors.headers");
        if (!headers.isEmpty()) {
            b.allowHeaders(headers.toArray(String[]::new));
        }
        List<String> exposed = config.getList("marlin.cors.expose-headers");
        if (!exposed.isEmpty()) {
            b.exposeHeaders(exposed.toArray(String[]::new));
        }
        return Optional.of(b.build());
    }

    /** Whether a browser on {@code origin} may call the API. */
    public boolean allows(String origin) {
        if (anyOrigin) {
            return true;
        }
        String normalized = origin.toLowerCase(Locale.ROOT);
        return origins.contains(normalized) || wildcards.stream().anyMatch(w -> w.matches(normalized));
    }

    @Override
    public void handle(Context ctx, Next next) throws Exception {
        String origin = ctx.header("Origin").orElse(null);
        boolean preflight = ctx.method() == HttpMethod.OPTIONS && ctx.header("Access-Control-Request-Method").isPresent();
        if (!anyOrigin) {
            vary(ctx, "Origin");          // the answer depends on the origin, so caches must key on it
        }
        if (origin == null) {
            next.run();
            return;
        }
        boolean allowed = allows(origin);
        if (preflight) {
            vary(ctx, "Access-Control-Request-Method");
            vary(ctx, "Access-Control-Request-Headers");
            if (!allowed) {
                throw new HttpStatusException(403, "Origin " + origin + " may not call this API. Add it to marlin.cors.origins"
                    + " if browsers on it should.");
            }
            allowOrigin(ctx, origin);
            ctx.header("Access-Control-Allow-Methods", methods);
            ctx.header("Access-Control-Allow-Headers", headers);
            ctx.header("Access-Control-Max-Age", maxAge);
            ctx.noContent();
            return;
        }
        if (allowed) {
            allowOrigin(ctx, origin);
            if (!exposed.isEmpty()) {
                ctx.header("Access-Control-Expose-Headers", exposed);
            }
        }
        next.run();
    }

    private void allowOrigin(Context ctx, String origin) {
        ctx.header("Access-Control-Allow-Origin", anyOrigin ? "*" : origin);
        if (credentials) {
            ctx.header("Access-Control-Allow-Credentials", "true");
        }
    }

    private static void vary(Context ctx, String header) {
        String current = ctx.responseHeader("Vary").orElse("");
        boolean present = java.util.Arrays.stream(current.split(",")).map(String::strip).anyMatch(header::equalsIgnoreCase);
        if (!present) {
            ctx.header("Vary", current.isBlank() ? header : current + ", " + header);
        }
    }

    public static final class Builder {
        private final Set<String> origins = new LinkedHashSet<>();
        private final Set<String> methods = new LinkedHashSet<>(DEFAULT_METHODS);
        private final Set<String> headers = new LinkedHashSet<>(DEFAULT_HEADERS);
        private final Set<String> exposed = new LinkedHashSet<>(DEFAULT_EXPOSED);
        private boolean credentials;
        private Duration maxAge = Duration.ofMinutes(10);

        /**
         * Origins as browsers send them: {@code https://app.example.com} or
         * {@code http://localhost:5173}, no path or trailing slash. {@code https://*.example.com}
         * allows every subdomain; {@code *} allows every origin, without credentials.
         */
        public Builder allowOrigins(String... values) {
            origins.addAll(List.of(values));
            return this;
        }

        /** Methods allowed from other origins. Default GET, HEAD, POST, PUT, PATCH, DELETE. */
        public Builder allowMethods(String... values) {
            methods.clear();
            methods.addAll(List.of(values));
            return this;
        }

        /**
         * Request headers allowed from other origins. Default Content-Type, Authorization,
         * Idempotency-Key, X-CSRF-Token, X-Request-Id, X-Device-Id and X-Marlin-Device.
         */
        public Builder allowHeaders(String... values) {
            headers.clear();
            headers.addAll(List.of(values));
            return this;
        }

        /**
         * Response headers scripts on other origins may read. Default X-Request-Id, Location,
         * Retry-After, the RateLimit headers, Idempotent-Replayed and WWW-Authenticate. Marlin-Api
         * is always added, for the TypeScript client.
         */
        public Builder exposeHeaders(String... values) {
            exposed.clear();
            exposed.addAll(List.of(values));
            return this;
        }

        /** Let browsers send cookies and read the response. Needs listed origins, not {@code *}. */
        public Builder allowCredentials(boolean value) {
            credentials = value;
            return this;
        }

        /** How long browsers may cache a preflight answer. Default 10 minutes; Chrome caps it at 2 hours. */
        public Builder maxAge(Duration value) {
            maxAge = value;
            return this;
        }

        public Cors build() {
            if (origins.isEmpty()) {
                throw new IllegalStateException("CORS needs at least one origin: set marlin.cors.origins, such as"
                    + " [http://localhost:5173], or call allowOrigins(...).");
            }
            boolean any = false;
            Set<String> exact = new LinkedHashSet<>();
            List<Wildcard> wildcards = new ArrayList<>();
            for (String raw : origins) {
                String origin = raw.strip();
                if (origin.equals("*")) {
                    any = true;
                    continue;
                }
                if (origin.equalsIgnoreCase("null")) {
                    throw new IllegalStateException("CORS origin 'null' is what sandboxed frames and local files send,"
                        + " so allowing it allows all of them. List real origins instead.");
                }
                String lower = origin.toLowerCase(Locale.ROOT);
                var m = ORIGIN.matcher(lower);
                if (!m.matches()) {
                    String hint = lower.matches("https?://[^/]+/.*")
                        ? " Origins have no path: use " + lower.substring(0, lower.indexOf('/', lower.indexOf("//") + 2)) + "."
                        : " Write it as a browser sends it, such as https://app.example.com or http://localhost:5173.";
                    throw new IllegalStateException("CORS origin '" + origin + "' isn't an origin." + hint);
                }
                if (m.group(2) != null) {
                    wildcards.add(new Wildcard(m.group(1), m.group(3), m.group(5)));
                } else {
                    exact.add(lower);
                }
            }
            if (credentials && any) {
                throw new IllegalStateException("CORS can't allow credentials for every origin ('*'). List the origins"
                    + " in marlin.cors.origins.");
            }
            if (maxAge.isNegative()) {
                throw new IllegalStateException("marlin.cors.max-age can't be negative.");
            }
            return new Cors(this, any, Set.copyOf(exact), List.copyOf(wildcards));
        }
    }
}
