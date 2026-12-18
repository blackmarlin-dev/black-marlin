package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Sets the response headers an API should send, on every response including errors. The app adds
 * it after CORS unless {@code marlin.security-headers.enabled} is false. A handler can override any
 * of them by setting the header itself.
 *
 * <table>
 *   <caption>Headers and defaults</caption>
 *   <tr><th>Header</th><th>Default</th></tr>
 *   <tr><td>X-Content-Type-Options</td><td>nosniff</td></tr>
 *   <tr><td>X-Frame-Options</td><td>DENY</td></tr>
 *   <tr><td>Content-Security-Policy</td><td>frame-ancestors 'none'</td></tr>
 *   <tr><td>Referrer-Policy</td><td>no-referrer</td></tr>
 *   <tr><td>Cache-Control</td><td>no-store</td></tr>
 *   <tr><td>Strict-Transport-Security</td><td>max-age=31536000</td></tr>
 * </table>
 *
 * <p>Change one with {@code marlin.security-headers.<header name in lower case>}, such as
 * {@code marlin.security-headers.strict-transport-security: max-age=63072000; includeSubDomains},
 * or set it to {@code off} to leave it out.
 */
public final class SecurityHeaders implements Middleware {

    /** The headers and their defaults. */
    public static final Map<String, String> DEFAULTS = defaults();

    private final Map<String, String> headers;

    private SecurityHeaders(Map<String, String> headers) {
        this.headers = Map.copyOf(headers);
    }

    private static Map<String, String> defaults() {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("X-Content-Type-Options", "nosniff");
        d.put("X-Frame-Options", "DENY");
        d.put("Content-Security-Policy", "frame-ancestors 'none'");
        d.put("Referrer-Policy", "no-referrer");
        d.put("Cache-Control", "no-store");
        d.put("Strict-Transport-Security", "max-age=31536000");
        return java.util.Collections.unmodifiableMap(d);
    }

    /**
     * The middleware from {@code marlin.security-headers.*}, or empty when
     * {@code marlin.security-headers.enabled} is false.
     *
     * @param config the app config
     * @return the middleware, unless turned off
     */
    public static Optional<SecurityHeaders> fromConfig(Config config) {
        if (!config.getBoolean("marlin.security-headers.enabled", true)) {
            return Optional.empty();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        DEFAULTS.forEach((name, value) -> {
            String set = config.getString("marlin.security-headers." + name.toLowerCase(java.util.Locale.ROOT), value).strip();
            if (!set.equalsIgnoreCase("off")) {
                if (set.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
                    throw new IllegalStateException("marlin.security-headers." + name.toLowerCase(java.util.Locale.ROOT)
                        + " contains a control character. Put the header value on one line.");
                }
                headers.put(name, set);
            }
        });
        return Optional.of(new SecurityHeaders(headers));
    }

    /** The headers this middleware sets. */
    public Map<String, String> headers() {
        return headers;
    }

    @Override
    public void handle(Context ctx, Next next) throws Exception {
        headers.forEach(ctx::header);
        next.run();
    }
}
