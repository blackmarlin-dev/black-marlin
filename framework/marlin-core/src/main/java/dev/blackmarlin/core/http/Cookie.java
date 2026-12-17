package dev.blackmarlin.core.http;

import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A cookie to set with {@link Context#cookie(Cookie)}. Cookies are {@code HttpOnly},
 * {@code Secure}, {@code SameSite=Lax} and {@code Path=/} unless you say otherwise, and last for the
 * browser session unless given a {@link #maxAge(Duration)}.
 *
 * <pre>{@code
 * ctx.cookie(Cookie.of("theme", "dark").maxAge(Duration.ofDays(365)).httpOnly(false));
 * ctx.cookie(Cookie.expired("theme"));     // deletes it
 * }</pre>
 *
 * @param name     the cookie name: letters, digits and {@code !#$%&'*+-.^_`|~}
 * @param value    the value: printable ASCII without spaces, quotes, commas, semicolons or backslashes
 * @param path     the path it's sent for
 * @param domain   the domain it's sent to, or null for this host only
 * @param maxAge   how long it lasts, or null for the browser session; zero deletes it
 * @param secure   sent over HTTPS only
 * @param httpOnly hidden from JavaScript
 * @param sameSite when it's sent with cross-site requests
 */
public record Cookie(String name, String value, String path, String domain, Duration maxAge, boolean secure,
                     boolean httpOnly, SameSite sameSite) {

    /** When browsers send a cookie with requests from other sites. */
    public enum SameSite {
        /** Never with cross-site requests. */
        STRICT("Strict"),
        /** With top-level navigations from other sites (links), not with their forms, fetches or frames. */
        LAX("Lax"),
        /** With every request; needs {@code Secure}. For an API on another site than its frontend. */
        NONE("None");

        private final String attribute;

        SameSite(String attribute) {
            this.attribute = attribute;
        }
    }

    private static final Pattern NAME = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");
    private static final Pattern VALUE = Pattern.compile("[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]*");

    public Cookie {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(sameSite, "sameSite");
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Cookie name '" + name + "' has characters cookies can't carry."
                + " Use letters, digits, '-' and '_'.");
        }
        if (!VALUE.matcher(value).matches()) {
            throw new IllegalArgumentException("The value of cookie '" + name + "' has spaces, quotes, commas, semicolons"
                + " or non-ASCII characters. Encode it first, for example with Base64.getUrlEncoder().");
        }
        if (sameSite == SameSite.NONE && !secure) {
            throw new IllegalArgumentException("Cookie '" + name + "' is SameSite=None without Secure, which browsers"
                + " reject. Keep it secure, or use SameSite.LAX.");
        }
        if (name.startsWith("__Host-") && (!secure || domain != null || !"/".equals(path))) {
            throw new IllegalArgumentException("Cookie '" + name + "' starts with __Host-, so it must be Secure, have"
                + " Path=/ and no Domain; browsers drop it otherwise.");
        }
        if (name.startsWith("__Secure-") && !secure) {
            throw new IllegalArgumentException("Cookie '" + name + "' starts with __Secure-, so it must be Secure.");
        }
    }

    /** A cookie with the safe defaults: HttpOnly, Secure, SameSite=Lax, Path=/, for the browser session. */
    public static Cookie of(String name, String value) {
        return new Cookie(name, value, "/", null, null, true, true, SameSite.LAX);
    }

    /** Deletes the cookie: an empty value that expires now. Path and domain must match the original's. */
    public static Cookie expired(String name) {
        return of(name, "").maxAge(Duration.ZERO);
    }

    public Cookie path(String path) {
        return new Cookie(name, value, path, domain, maxAge, secure, httpOnly, sameSite);
    }

    public Cookie domain(String domain) {
        return new Cookie(name, value, path, domain, maxAge, secure, httpOnly, sameSite);
    }

    public Cookie maxAge(Duration maxAge) {
        return new Cookie(name, value, path, domain, maxAge, secure, httpOnly, sameSite);
    }

    public Cookie secure(boolean secure) {
        return new Cookie(name, value, path, domain, maxAge, secure, httpOnly, sameSite);
    }

    public Cookie httpOnly(boolean httpOnly) {
        return new Cookie(name, value, path, domain, maxAge, secure, httpOnly, sameSite);
    }

    public Cookie sameSite(SameSite sameSite) {
        return new Cookie(name, value, path, domain, maxAge, secure, httpOnly, sameSite);
    }

    /** The {@code Set-Cookie} header value. */
    public String toHeader() {
        StringBuilder out = new StringBuilder(name).append('=').append(value);
        if (path != null) {
            out.append("; Path=").append(path);
        }
        if (domain != null) {
            out.append("; Domain=").append(domain);
        }
        if (maxAge != null) {
            out.append("; Max-Age=").append(Math.max(0, maxAge.toSeconds()));
        }
        if (secure) {
            out.append("; Secure");
        }
        if (httpOnly) {
            out.append("; HttpOnly");
        }
        out.append("; SameSite=").append(sameSite.attribute);
        return out.toString();
    }

    @Override
    public String toString() {
        return "Cookie[" + name + "]";      // values are often secrets
    }
}
