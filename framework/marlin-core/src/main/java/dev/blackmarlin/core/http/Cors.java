package dev.blackmarlin.core.http;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** CORS middleware. Answers preflight requests itself and adds headers to the rest. */
public final class Cors {

    private Cors() {
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Set<String> origins = new LinkedHashSet<>();
        private final Set<String> methods = new LinkedHashSet<>(List.of("GET", "POST", "PUT", "PATCH", "DELETE"));
        private final Set<String> headers = new LinkedHashSet<>(List.of("Content-Type", "Authorization"));
        private boolean credentials;
        private int maxAgeSeconds = 600;

        public Builder allowOrigins(String... values) {
            origins.addAll(List.of(values));
            return this;
        }

        public Builder allowMethods(String... values) {
            methods.clear();
            methods.addAll(List.of(values));
            return this;
        }

        public Builder allowHeaders(String... values) {
            headers.clear();
            headers.addAll(List.of(values));
            return this;
        }

        public Builder allowCredentials(boolean value) {
            credentials = value;
            return this;
        }

        public Builder maxAgeSeconds(int value) {
            maxAgeSeconds = value;
            return this;
        }

        public Middleware build() {
            if (origins.isEmpty()) {
                throw new IllegalStateException("CORS needs at least one origin: call allowOrigins(...)");
            }
            if (credentials && origins.contains("*")) {
                throw new IllegalStateException("CORS can't allow credentials for every origin ('*'). List the origins.");
            }
            Set<String> allowed = Set.copyOf(origins);
            String methodList = String.join(", ", methods);
            String headerList = String.join(", ", headers);
            boolean allowCredentials = credentials;
            int maxAge = maxAgeSeconds;
            return (ctx, next) -> {
                String origin = ctx.header("Origin").orElse(null);
                boolean ok = origin != null && (allowed.contains("*") || allowed.contains(origin));
                if (ok) {
                    ctx.header("Access-Control-Allow-Origin", allowed.contains("*") ? "*" : origin);
                    ctx.header("Vary", "Origin");
                    if (allowCredentials) {
                        ctx.header("Access-Control-Allow-Credentials", "true");
                    }
                }
                boolean preflight = ctx.method() == HttpMethod.OPTIONS
                    && ctx.header("Access-Control-Request-Method").isPresent();
                if (preflight) {
                    if (ok) {
                        ctx.header("Access-Control-Allow-Methods", methodList);
                        ctx.header("Access-Control-Allow-Headers", headerList);
                        ctx.header("Access-Control-Max-Age", Integer.toString(maxAge));
                    }
                    ctx.noContent();
                    return;
                }
                next.run();
            };
        }
    }
}
