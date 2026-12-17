package dev.blackmarlin.security;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.HttpStatusException;
import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Requires a valid {@code Authorization: Bearer <jwt>} header (HS256). Sets the request's
 * {@link Principal}. Missing or invalid tokens get 401.
 *
 * <pre>{@code
 * @Provides
 * static JwtGuard jwtGuard(Config config) {
 *     return JwtGuard.builder().secret(config.require("auth.jwt-secret")).issuer("acme").build();
 * }
 * }</pre>
 */
public final class JwtGuard implements Guard {

    private final String secret;
    private final String issuer;
    private final String rolesClaim;
    private final long leewaySeconds;
    private final Clock clock;

    private JwtGuard(Builder b) {
        this.secret = b.secret;
        this.issuer = b.issuer;
        this.rolesClaim = b.rolesClaim;
        this.leewaySeconds = b.leewaySeconds;
        this.clock = b.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean canActivate(Context ctx) {
        String header = ctx.header("Authorization").orElseThrow(
            () -> HttpStatusException.unauthorized("Missing Authorization header"));
        if (!header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw HttpStatusException.unauthorized("Authorization must be 'Bearer <token>'");
        }
        Map<String, Object> claims;
        try {
            claims = Jwt.verify(header.substring(7).trim(), secret);
        } catch (RuntimeException e) {
            throw HttpStatusException.unauthorized("Invalid token");
        }
        long now = clock.instant().getEpochSecond();
        if (claims.get("exp") instanceof Number exp && now > exp.longValue() + leewaySeconds) {
            throw HttpStatusException.unauthorized("Token expired");
        }
        if (issuer != null && !issuer.equals(claims.get("iss"))) {
            throw HttpStatusException.unauthorized("Token issuer not accepted");
        }
        Set<String> roles = new LinkedHashSet<>();
        if (claims.get(rolesClaim) instanceof List<?> list) {
            list.forEach(r -> roles.add(String.valueOf(r)));
        }
        String subject = claims.get("sub") == null ? "" : claims.get("sub").toString();
        ctx.attribute(Principal.ATTRIBUTE, new Principal(subject, Set.copyOf(roles), Map.copyOf(claims)));
        ctx.attribute(Context.SUBJECT, subject);
        return true;
    }

    public static final class Builder {
        private String secret;
        private String issuer;
        private String rolesClaim = "roles";
        private long leewaySeconds = 30;
        private Clock clock = Clock.systemUTC();

        public Builder secret(String secret) {
            this.secret = secret;
            return this;
        }

        public Builder issuer(String issuer) {
            this.issuer = issuer;
            return this;
        }

        public Builder rolesClaim(String claim) {
            this.rolesClaim = claim;
            return this;
        }

        public Builder leewaySeconds(long seconds) {
            this.leewaySeconds = seconds;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public JwtGuard build() {
            if (secret == null || secret.length() < 32) {
                throw new IllegalStateException("JwtGuard needs a secret of at least 32 characters. Set it from config,"
                    + " for example auth.jwt-secret: ${JWT_SECRET}.");
            }
            return new JwtGuard(this);
        }
    }
}
