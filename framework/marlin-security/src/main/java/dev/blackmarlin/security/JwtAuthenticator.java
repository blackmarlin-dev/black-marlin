package dev.blackmarlin.security;

import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Signs callers in from an {@code Authorization: Bearer <jwt>} header (HS256). Requests without
 * the header are left to other authenticators, and get 401 if none recognises them; a token that's
 * present but invalid, expired or for another audience gets 401 straight away.
 *
 * <pre>{@code
 * @Provides
 * static JwtAuthenticator jwt(Config config) {
 *     return JwtAuthenticator.builder()
 *         .secret(config.require("auth.jwt-secret"))
 *         .issuer("https://id.acme.dev")
 *         .audience("orders-api")
 *         .build();
 * }
 * }</pre>
 *
 * <p>Roles come from the {@code roles} claim and permissions from {@code permissions}, each a list
 * or a space-separated string; both claim names can be changed, for example to OAuth's
 * {@code scope}. Tokens must carry {@code exp} unless {@link Builder#allowTokensWithoutExpiry()}.
 */
public final class JwtAuthenticator implements Authenticator {

    private final String secret;
    private final String issuer;
    private final String audience;
    private final String rolesClaim;
    private final String permissionsClaim;
    private final long leewaySeconds;
    private final boolean requireExpiry;
    private final Clock clock;

    private JwtAuthenticator(Builder b) {
        this.secret = b.secret;
        this.issuer = b.issuer;
        this.audience = b.audience;
        this.rolesClaim = b.rolesClaim;
        this.permissionsClaim = b.permissionsClaim;
        this.leewaySeconds = b.leewaySeconds;
        this.requireExpiry = b.requireExpiry;
        this.clock = b.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public Optional<Principal> authenticate(Context ctx) {
        Optional<String> header = ctx.header("Authorization");
        if (header.isEmpty() || !header.get().regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        Map<String, Object> claims;
        try {
            claims = Jwt.verify(header.get().substring(7).trim(), secret);
        } catch (RuntimeException e) {
            throw invalid("the token isn't a valid HS256 JWT signed with this app's secret");
        }
        long now = clock.instant().getEpochSecond();
        Object exp = claims.get("exp");
        if (exp == null && requireExpiry) {
            throw invalid("the token has no exp claim. Issue tokens with an expiry");
        }
        if (exp != null && !(exp instanceof Number)) {
            throw invalid("exp must be a number of seconds since 1970");
        }
        if (exp instanceof Number e && now > e.longValue() + leewaySeconds) {
            throw invalid("the token expired");
        }
        if (claims.get("nbf") instanceof Number nbf && now + leewaySeconds < nbf.longValue()) {
            throw invalid("the token isn't valid yet (nbf is in the future)");
        }
        if (issuer != null && !issuer.equals(claims.get("iss"))) {
            throw invalid("the token's issuer isn't accepted");
        }
        if (audience != null && !names(claims.get("aud")).contains(audience)) {
            throw invalid("the token isn't for this API (aud doesn't include " + audience + ")");
        }
        Object sub = claims.get("sub");
        if (sub == null || sub.toString().isBlank()) {
            throw invalid("the token has no sub claim naming the caller");
        }
        return Optional.of(new Principal(sub.toString(), names(claims.get(rolesClaim)), names(claims.get(permissionsClaim)), claims));
    }

    private HttpStatusException invalid(String why) {
        return HttpStatusException.unauthorized("Invalid bearer token: " + why + ".");
    }

    /** A claim holding names: a JSON list, or a space-separated string like OAuth's scope. */
    private static Set<String> names(Object claim) {
        Set<String> names = new LinkedHashSet<>();
        if (claim instanceof Collection<?> list) {
            list.forEach(n -> names.add(String.valueOf(n)));
        } else if (claim instanceof String text) {
            for (String n : text.trim().split("\\s+")) {
                if (!n.isEmpty()) {
                    names.add(n);
                }
            }
        }
        return names;
    }

    @Override
    public String challenge() {
        return "Bearer";
    }

    @Override
    public String hint() {
        return "send an Authorization: Bearer <token> header";
    }

    @Override
    public Map<String, Map<String, Object>> openApiSchemes() {
        return Map.of("bearerAuth", Map.of("type", "http", "scheme", "bearer", "bearerFormat", "JWT"));
    }

    public static final class Builder {
        private String secret;
        private String issuer;
        private String audience;
        private String rolesClaim = "roles";
        private String permissionsClaim = "permissions";
        private long leewaySeconds = 30;
        private boolean requireExpiry = true;
        private Clock clock = Clock.systemUTC();

        private Builder() {
        }

        /** The HS256 secret, at least 32 characters. Read it from config: {@code auth.jwt-secret: ${JWT_SECRET}}. */
        public Builder secret(String secret) {
            this.secret = secret;
            return this;
        }

        /** Only accept tokens whose {@code iss} is this value. */
        public Builder issuer(String issuer) {
            this.issuer = issuer;
            return this;
        }

        /** Only accept tokens whose {@code aud} is or includes this value, such as {@code orders-api}. */
        public Builder audience(String audience) {
            this.audience = audience;
            return this;
        }

        /** The claim with the caller's roles. Default {@code roles}. */
        public Builder rolesClaim(String claim) {
            this.rolesClaim = claim;
            return this;
        }

        /** The claim with the caller's permissions. Default {@code permissions}; OAuth servers often use {@code scope}. */
        public Builder permissionsClaim(String claim) {
            this.permissionsClaim = claim;
            return this;
        }

        /** Clock skew allowed on {@code exp} and {@code nbf}. Default 30 seconds. */
        public Builder leewaySeconds(long seconds) {
            this.leewaySeconds = seconds;
            return this;
        }

        /** Accept tokens without {@code exp}. They never expire, so only use this for tokens you can revoke another way. */
        public Builder allowTokensWithoutExpiry() {
            this.requireExpiry = false;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public JwtAuthenticator build() {
            if (secret == null || secret.length() < 32) {
                throw new IllegalStateException("JwtAuthenticator needs a secret of at least 32 characters. Set it from"
                    + " config, for example auth.jwt-secret: ${JWT_SECRET}, and put a long random value in .env.");
            }
            if (leewaySeconds < 0) {
                throw new IllegalStateException("leewaySeconds can't be negative. Use 0 for no clock skew, or a few seconds.");
            }
            return new JwtAuthenticator(this);
        }
    }
}
