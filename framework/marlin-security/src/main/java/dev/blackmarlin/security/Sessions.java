package dev.blackmarlin.security;

import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Cookie;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Cookie sessions for browsers, with CSRF protection. {@link #start(Context, Principal)} after
 * checking a password sets an {@code HttpOnly} session cookie and returns a CSRF token. As an
 * {@link Authenticator}, it then signs in requests that carry the cookie; requests that change
 * things (anything but GET, HEAD and OPTIONS) must also send the token, which other sites can't
 * read, so they can't make the browser act for the user. JavaScript sends it in
 * {@code X-CSRF-Token}; an HTML form sends it in a hidden {@code _csrf} field. Rendered views get
 * it as {@code csrfToken}.
 *
 * <p>The cookie is {@code __Host-session}: Secure, HttpOnly, SameSite=Lax, Path=/, no Domain,
 * ending with the browser session. The store keeps only a hash of its value. Sessions end after
 * {@code idle-timeout} without requests (default 30 minutes) and {@code absolute-timeout} after
 * sign-in (default 12 hours), whichever comes first.
 *
 * <p>Requests with an {@code Authorization} header are left to the other authenticators, so a
 * browser with a stale cookie can still call with a token.
 */
public final class Sessions implements Authenticator, dev.blackmarlin.core.spi.ViewGlobals {

    /** The request header that carries the CSRF token. */
    public static final String CSRF_HEADER = "X-CSRF-Token";

    /** The form field that carries the CSRF token in url-encoded HTML forms. */
    public static final String CSRF_FIELD = "_csrf";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Duration TOUCH_EVERY = Duration.ofMinutes(1);
    private static final String CURRENT = "marlin.session";

    /** What {@link #start} returns: give the CSRF token to the client's JavaScript. */
    public record Started(String csrfToken, Instant expiresAt) {

        @Override
        public String toString() {
            return "Started[expiresAt=" + expiresAt + "]";
        }
    }

    private final SessionStore store;
    private final String cookieName;
    private final boolean secure;
    private final Cookie.SameSite sameSite;
    private final Duration idleTimeout;
    private final Duration absoluteTimeout;
    private final Clock clock;

    private Sessions(Builder b) {
        this.store = b.store;
        this.secure = b.secure;
        this.cookieName = b.cookieName != null ? b.cookieName : secure ? "__Host-session" : "session";
        this.sameSite = b.sameSite;
        this.idleTimeout = b.idleTimeout;
        this.absoluteTimeout = b.absoluteTimeout;
        this.clock = b.clock;
    }

    public static Builder builder(SessionStore store) {
        return new Builder(store);
    }

    /**
     * Signs {@code principal} in with a new session cookie. Any session the request already had
     * ends, so a cookie planted before sign-in is worthless afterwards.
     */
    public Started start(Context ctx, Principal principal) {
        ctx.cookie(cookieName).ifPresent(old -> store.delete(ApiKeys.hash(old)));
        String id = random(32);
        Instant now = clock.instant();
        Instant expiresAt = min(now.plus(idleTimeout), now.plus(absoluteTimeout));
        java.util.List<String> amr = principal.claims().get("amr") instanceof java.util.Collection<?> methods
            ? methods.stream().map(String::valueOf).toList() : java.util.List.of();
        Session session = new Session(ApiKeys.hash(id), principal.subject(), principal.roles(), principal.permissions(),
            random(32), now, now, expiresAt, amr);
        store.save(session);
        ctx.cookie(cookie(id));
        ctx.attribute(CURRENT, session);
        return new Started(session.csrfToken(), expiresAt);
    }

    /** The request's live session, if its cookie names one. */
    public Optional<Session> current(Context ctx) {
        Session known = ctx.attribute(CURRENT);
        if (known != null) {
            return Optional.of(known);
        }
        Optional<Session> found = ctx.cookie(cookieName).flatMap(id -> store.find(ApiKeys.hash(id)))
            .filter(s -> clock.instant().isBefore(s.expiresAt()));
        found.ifPresent(s -> ctx.attribute(CURRENT, s));
        return found;
    }

    /** Ends the request's session and deletes the cookie. Safe to call without one. */
    public void end(Context ctx) {
        ctx.cookie(cookieName).ifPresent(id -> store.delete(ApiKeys.hash(id)));
        ctx.cookie(Cookie.expired(cookieName).secure(secure).sameSite(sameSite));
        ctx.attribute(CURRENT, null);
    }

    /** Ends one session by its stored id hash ({@link Session#idHash()}), such as when its device is signed out. */
    public void end(String idHash) {
        if (idHash != null) {
            store.delete(idHash);
        }
    }

    /** Ends every session of {@code subject}, such as after a password change or when disabling them. */
    public int endAllFor(String subject) {
        return store.deleteAllFor(subject);
    }

    @Override
    public Optional<Principal> authenticate(Context ctx) {
        if (ctx.header("Authorization").isPresent() || ctx.cookie(cookieName).isEmpty()) {
            return Optional.empty();
        }
        Optional<Session> found = current(ctx);
        if (found.isEmpty()) {
            return Optional.empty();       // expired or unknown: the 401 says how to sign in
        }
        Session session = found.get();
        if (changesThings(ctx.method())) {
            String sent = ctx.header(CSRF_HEADER).orElseGet(() -> formToken(ctx));
            if (!MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8), session.csrfToken().getBytes(StandardCharsets.UTF_8))) {
                // The page that sent it may be another site's, riding on the user's cookie.
                dev.blackmarlin.core.audit.Audit.denied("session.csrf-rejected", session.subject(),
                    Map.of("reason", sent.isEmpty() ? "missing-token" : "wrong-token"));
                throw new HttpStatusException(403, (sent.isEmpty() ? "Missing " : "Wrong ") + CSRF_HEADER + " header (or "
                    + CSRF_FIELD + " form field). Requests signed in with the session cookie that change things must send the"
                    + " csrfToken returned at sign-in: in the header from JavaScript, or in a hidden " + CSRF_FIELD + " field of a"
                    + " form.");
            }
        }
        Instant now = clock.instant();
        if (Duration.between(session.lastSeenAt(), now).compareTo(TOUCH_EVERY) >= 0) {
            Instant expiresAt = min(now.plus(idleTimeout), session.createdAt().plus(absoluteTimeout));
            store.touch(session.idHash(), now, expiresAt);
        }
        // How and when they signed in, as a token would say it, so @SecondFactor works with sessions too.
        Map<String, Object> claims = session.amr().isEmpty() ? Map.of()
            : Map.of("amr", session.amr(), "auth_time", session.createdAt().getEpochSecond());
        return Optional.of(new Principal(session.subject(), session.roles(), session.permissions(), claims));
    }

    /** The token from a url-encoded form's {@value #CSRF_FIELD} field; the form stays readable by the route. */
    private static String formToken(Context ctx) {
        String type = ctx.header("Content-Type").map(dev.blackmarlin.core.http.MediaTypes::essence).orElse("");
        return type.equals("application/x-www-form-urlencoded") ? ctx.form().text(CSRF_FIELD).orElse("") : "";
    }

    /** Gives rendered views the session's CSRF token as {@code csrfToken}, for a form's hidden {@code _csrf} field. */
    @Override
    public Map<String, ?> globals(Context ctx) {
        return current(ctx).map(s -> Map.of("csrfToken", s.csrfToken())).orElse(Map.of());
    }

    @Override
    public String hint() {
        return "sign in for a session cookie, or send an Authorization header";
    }

    @Override
    public Map<String, Map<String, Object>> openApiSchemes() {
        return Map.of("sessionCookie", Map.of("type", "apiKey", "in", "cookie", "name", cookieName));
    }

    /** The cookie's name: {@code __Host-session} unless changed or not secure. */
    public String cookieName() {
        return cookieName;
    }

    private Cookie cookie(String value) {
        return Cookie.of(cookieName, value).secure(secure).sameSite(sameSite);
    }

    private static boolean changesThings(HttpMethod method) {
        return method != HttpMethod.GET && method != HttpMethod.HEAD && method != HttpMethod.OPTIONS;
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static String random(int bytes) {
        byte[] out = new byte[bytes];
        RANDOM.nextBytes(out);
        return ENCODER.encodeToString(out);
    }

    public static final class Builder {
        private final SessionStore store;
        private String cookieName;
        private boolean secure = true;
        private Cookie.SameSite sameSite = Cookie.SameSite.LAX;
        private Duration idleTimeout = Duration.ofMinutes(30);
        private Duration absoluteTimeout = Duration.ofHours(12);
        private Clock clock = Clock.systemUTC();

        private Builder(SessionStore store) {
            this.store = Objects.requireNonNull(store, "store");
        }

        /** The cookie's name. Default {@code __Host-session}, or {@code session} when not secure. */
        public Builder cookieName(String name) {
            this.cookieName = name;
            return this;
        }

        /**
         * Send the cookie over HTTPS only. Default true. Browsers treat http://localhost as secure,
         * so turn it off only for plain-HTTP hosts other than localhost.
         */
        public Builder secure(boolean secure) {
            this.secure = secure;
            return this;
        }

        /**
         * Default {@code LAX}. Use {@code NONE} only when the frontend is on another site than the
         * API (not just another subdomain); CSRF tokens still protect it.
         */
        public Builder sameSite(Cookie.SameSite sameSite) {
            this.sameSite = Objects.requireNonNull(sameSite);
            return this;
        }

        /** How long a session lasts without requests. Default 30 minutes. */
        public Builder idleTimeout(Duration timeout) {
            this.idleTimeout = timeout;
            return this;
        }

        /** How long a session lasts after sign-in, however active. Default 12 hours. */
        public Builder absoluteTimeout(Duration timeout) {
            this.absoluteTimeout = timeout;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /**
         * Reads {@code marlin.sessions.idle-timeout}, {@code .absolute-timeout},
         * {@code .cookie-name}, {@code .secure} and {@code .same-site} (lax, strict or none).
         */
        public Builder fromConfig(Config config) {
            String p = "marlin.sessions.";
            idleTimeout = config.getDuration(p + "idle-timeout", idleTimeout);
            absoluteTimeout = config.getDuration(p + "absolute-timeout", absoluteTimeout);
            config.get(p + "cookie-name").ifPresent(this::cookieName);
            secure = config.getBoolean(p + "secure", secure);
            Optional<String> site = config.get(p + "same-site");
            if (site.isPresent()) {
                try {
                    sameSite = Cookie.SameSite.valueOf(site.get().strip().toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException("marlin.sessions.same-site is '" + site.get() + "'. Use lax, strict or none.");
                }
            }
            return this;
        }

        public Sessions build() {
            if (idleTimeout.isNegative() || idleTimeout.isZero() || absoluteTimeout.compareTo(idleTimeout) < 0) {
                throw new IllegalStateException("Session timeouts must be positive, and absolute-timeout (" + absoluteTimeout
                    + ") at least idle-timeout (" + idleTimeout + ").");
            }
            Sessions sessions = new Sessions(this);
            // Validates the cookie settings now rather than at the first sign-in.
            sessions.cookie("x");
            return sessions;
        }
    }
}
