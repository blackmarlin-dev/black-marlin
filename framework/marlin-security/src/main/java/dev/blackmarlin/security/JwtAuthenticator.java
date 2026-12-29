package dev.blackmarlin.security;

import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import java.net.URI;
import java.net.http.HttpClient;
import java.security.Key;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Signs callers in from an {@code Authorization: Bearer <jwt>} header. Requests without the
 * header are left to other authenticators, and get 401 if none recognises them; a token that's
 * present but invalid, expired or for another audience gets 401 straight away.
 *
 * <p>Give it one key source:
 *
 * <ul>
 *   <li>{@link Builder#issuerUri} for tokens from an OIDC identity provider (Auth0, Keycloak,
 *       Entra ID, Cognito, Okta...): its keys are discovered, cached and rotated;
 *   <li>{@link Builder#jwksUri} for a JWKS address without discovery;
 *   <li>{@link Builder#publicKey} for one RSA or EC public key;
 *   <li>{@link Builder#secret} for HS256 tokens the app issues itself.
 * </ul>
 *
 * <pre>{@code
 * @Provides
 * static JwtAuthenticator jwt(Config config) {
 *     return JwtAuthenticator.builder()
 *         .issuerUri("https://id.acme.dev/")
 *         .audience("orders-api")
 *         .build();
 * }
 * }</pre>
 *
 * <p>Tokens from a provider must name this API in {@code aud}: set {@link Builder#audience}, or
 * call {@link Builder#anyAudience()} if the provider issues tokens for this API only. Roles come
 * from the {@code roles} claim and permissions from {@code permissions}, each a list or a
 * space-separated string; both claim names can be changed, for example to OAuth's
 * {@code scope}. Tokens must carry {@code exp} unless {@link Builder#allowTokensWithoutExpiry()}.
 */
public final class JwtAuthenticator implements Authenticator {

    /** Where the keys come from: one fixed key, or a JWKS. */
    private sealed interface Keys {
        List<Key> keysFor(JwtAlgorithm algorithm, String kid);
    }

    /**
     * The app's own key. When config rotates it, the previous key is still accepted until the
     * overlap ends, so tokens issued just before the rotation stay valid until they expire.
     */
    private static final class FixedKey implements Keys {
        private record State(Key key, Key previous, java.time.Instant previousUntil) {
        }

        private final Clock clock;
        private volatile State state;

        FixedKey(Key key, Clock clock) {
            this.clock = clock;
            this.state = new State(key, null, null);
        }

        public List<Key> keysFor(JwtAlgorithm algorithm, String kid) {
            State s = state;
            return s.previous() != null && clock.instant().isBefore(s.previousUntil()) ? List.of(s.key(), s.previous()) : List.of(s.key());
        }

        void rotate(Key next, Duration overlap) {
            state = new State(next, state.key(), clock.instant().plus(overlap));
        }
    }

    private record KeySet(Jwks jwks) implements Keys {
        public List<Key> keysFor(JwtAlgorithm algorithm, String kid) {
            return jwks.keysFor(algorithm, kid).stream().map(Jwks.Jwk::key).toList();
        }
    }

    private final Keys keys;
    private final Set<JwtAlgorithm> algorithms;
    private final String issuer;
    private final String audience;
    private final List<String> rolesClaims;
    private final List<String> permissionsClaims;
    private final long leewaySeconds;
    private final boolean requireExpiry;
    private final Clock clock;
    private final String describedAs;

    private JwtAuthenticator(Builder b, Keys keys, Set<JwtAlgorithm> algorithms) {
        this.keys = keys;
        this.algorithms = algorithms;
        this.issuer = b.issuer;
        this.audience = b.audience;
        this.rolesClaims = b.rolesClaims;
        this.permissionsClaims = b.permissionsClaims;
        this.leewaySeconds = b.leewaySeconds;
        this.requireExpiry = b.requireExpiry;
        this.clock = b.clock;
        this.describedAs = b.describedAs;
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
        Map<String, Object> claims = verify(header.get().substring(7).trim());
        return Optional.of(new Principal(claims.get("sub").toString(), names(claims, rolesClaims),
            names(claims, permissionsClaims), claims));
    }

    /**
     * Checks a token as {@link #authenticate} does, signature, expiry, issuer, audience and
     * subject, and returns its claims, such as an OIDC ID token's.
     *
     * @throws HttpStatusException 401 saying what's wrong with the token
     */
    public Map<String, Object> verify(String compact) {
        Jwt.Parsed token;
        try {
            token = Jwt.parse(compact);
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
        Object alg = token.header().get("alg");
        JwtAlgorithm algorithm = JwtAlgorithm.named(alg).filter(algorithms::contains).orElseThrow(() -> invalid(
            "it's signed with " + alg + ", and this API accepts " + names(algorithms)));
        String kid = token.header().get("kid") instanceof String k ? k : null;
        List<Key> candidates = keys.keysFor(algorithm, kid);
        if (candidates.stream().noneMatch(key -> Jwt.verify(token, algorithm, key))) {
            throw invalid(candidates.isEmpty() && kid != null ? "no known key has kid " + kid
                : "its signature doesn't match " + (keys instanceof FixedKey ? "this app's key" : "the identity provider's keys"));
        }
        Map<String, Object> claims = token.claims();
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
        return claims;
    }

    private HttpStatusException invalid(String why) {
        return HttpStatusException.unauthorized("Invalid " + describedAs + ": " + why + ".");
    }

    /** The names in every one of these claims, together. */
    private static Set<String> names(Map<String, Object> claims, List<String> paths) {
        Set<String> names = new LinkedHashSet<>();
        for (String path : paths) {
            names.addAll(names(claim(claims, path)));
        }
        return names;
    }

    /**
     * A claim by name, or by a path into nested objects such as Keycloak's
     * {@code realm_access.roles}. A claim whose whole name has dots, such as Auth0's
     * {@code https://acme.dev/roles}, is found by its name first.
     */
    static Object claim(Map<String, Object> claims, String path) {
        if (claims.containsKey(path)) {
            return claims.get(path);
        }
        Object at = claims;
        for (String part : path.split("\\.")) {
            if (!(at instanceof Map<?, ?> map)) {
                return null;
            }
            at = map.get(part);
        }
        return at;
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

    private static String names(Set<JwtAlgorithm> algorithms) {
        return algorithms.stream().map(Enum::name).collect(Collectors.joining(", "));
    }

    public static final class Builder {
        private String secret;
        private PublicKey publicKey;
        private URI jwksUri;
        private URI issuerUri;
        private boolean anyAudience;
        private Set<JwtAlgorithm> algorithms;
        private HttpClient http;
        private Duration keysRefresh = Duration.ofMinutes(10);
        private String issuer;
        private String audience;
        private List<String> rolesClaims = List.of("roles");
        private List<String> permissionsClaims = List.of("permissions");
        private long leewaySeconds = 30;
        private boolean requireExpiry = true;
        private Clock clock = Clock.systemUTC();
        private Config config;
        private String prefix;
        private String describedAs = "bearer token";

        private Builder() {
        }

        /**
         * What 401 messages call the token, such as {@code Firebase ID token}. Default
         * {@code bearer token}.
         */
        public Builder describedAs(String name) {
            this.describedAs = name;
            return this;
        }

        /** The HS256 secret, at least 32 characters. Read it from config: {@code auth.jwt-secret: ${JWT_SECRET}}. */
        public Builder secret(String secret) {
            this.secret = secret;
            return this;
        }

        /**
         * Verify tokens from an OIDC identity provider: its keys come from
         * {@code <issuer>/.well-known/openid-configuration}, and {@code iss} must equal this value.
         * Use exactly the issuer your tokens carry, trailing slash included.
         */
        public Builder issuerUri(String issuer) {
            this.issuerUri = URI.create(issuer);
            this.issuer = issuer;
            return this;
        }

        /** Verify tokens with the keys at this JWKS address, such as {@code https://id.acme.dev/jwks.json}. */
        public Builder jwksUri(String uri) {
            this.jwksUri = URI.create(uri);
            return this;
        }

        /** Verify tokens with one RSA (2048 bits or more) or EC public key. */
        public Builder publicKey(PublicKey key) {
            this.publicKey = key;
            return this;
        }

        /** Verify tokens with a PEM public key ({@code -----BEGIN PUBLIC KEY-----}), RSA or EC. */
        public Builder publicKey(String pem) {
            this.publicKey = pem(pem);
            return this;
        }

        /** The algorithms to accept. Default: HS256 with a secret; RS256/384/512 and ES256/384/512 with public keys. */
        public Builder algorithms(JwtAlgorithm... algorithms) {
            this.algorithms = algorithms.length == 0 ? null : EnumSet.copyOf(List.of(algorithms));
            return this;
        }

        /**
         * Accept provider tokens whatever their {@code aud}. Only for a provider (or tenant) that
         * issues tokens for this API alone; otherwise tokens meant for other APIs get in.
         */
        public Builder anyAudience() {
            this.anyAudience = true;
            return this;
        }

        /** How often to fetch the provider's keys again. Default 10 minutes; unknown key ids trigger a fetch sooner. */
        public Builder keysRefresh(Duration every) {
            this.keysRefresh = every;
            return this;
        }

        /** The HTTP client for discovery and JWKS requests. */
        public Builder httpClient(HttpClient client) {
            this.http = client;
            return this;
        }

        /**
         * Reads {@code <prefix>.jwt-secret}, {@code .issuer-uri}, {@code .jwks-uri},
         * {@code .public-key}, {@code .issuer}, {@code .audience}, and {@code .roles-claim} and
         * {@code .permissions-claim} (names separated by commas); blank values count as unset.
         */
        public Builder fromConfig(Config config, String prefix) {
            this.config = config;
            this.prefix = prefix;
            config.get(prefix + ".jwt-secret").filter(v -> !v.isBlank()).ifPresent(this::secret);
            config.get(prefix + ".issuer-uri").filter(v -> !v.isBlank()).ifPresent(this::issuerUri);
            config.get(prefix + ".jwks-uri").filter(v -> !v.isBlank()).ifPresent(this::jwksUri);
            config.get(prefix + ".public-key").filter(v -> !v.isBlank()).ifPresent(v -> publicKey(v));
            config.get(prefix + ".issuer").filter(v -> !v.isBlank()).ifPresent(this::issuer);
            config.get(prefix + ".audience").filter(v -> !v.isBlank()).ifPresent(this::audience);
            config.get(prefix + ".roles-claim").filter(v -> !v.isBlank()).ifPresent(v -> rolesClaim(v.split(",")));
            config.get(prefix + ".permissions-claim").filter(v -> !v.isBlank()).ifPresent(v -> permissionsClaim(v.split(",")));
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

        /**
         * The claims with the caller's roles, merged. Default {@code roles}. A dotted name is a path
         * into nested claims, as Keycloak issues them:
         * {@code rolesClaim("realm_access.roles", "resource_access.orders-api.roles")}.
         */
        public Builder rolesClaim(String... claims) {
            this.rolesClaims = claimNames(claims, "rolesClaim");
            return this;
        }

        /**
         * The claims with the caller's permissions, merged. Default {@code permissions}. For service
         * tokens from an OAuth server, {@code permissionsClaim("scope")} makes each scope a
         * permission, so {@code @Permission("invoices:write")} reads it.
         */
        public Builder permissionsClaim(String... claims) {
            this.permissionsClaims = claimNames(claims, "permissionsClaim");
            return this;
        }

        private static List<String> claimNames(String[] claims, String setting) {
            List<String> names = java.util.Arrays.stream(claims).map(String::trim).filter(c -> !c.isEmpty()).toList();
            if (names.isEmpty()) {
                throw new IllegalArgumentException(setting + " needs a claim name, such as \"roles\" or \"realm_access.roles\".");
            }
            return names;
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
            List<String> sources = new ArrayList<>();
            if (secret != null) {
                sources.add("secret");
            }
            if (issuerUri != null) {
                sources.add("issuerUri");
            }
            if (jwksUri != null) {
                sources.add("jwksUri");
            }
            if (publicKey != null) {
                sources.add("publicKey");
            }
            if (sources.isEmpty()) {
                throw new IllegalStateException("JwtAuthenticator needs a key source: issuerUri(...) for tokens from an OIDC"
                    + " identity provider, jwksUri(...) or publicKey(...), or secret(...) for HS256 tokens this app issues."
                    + " In config: auth.issuer-uri or auth.jwt-secret.");
            }
            if (sources.size() > 1) {
                throw new IllegalStateException("JwtAuthenticator has more than one key source: " + String.join(" and ", sources)
                    + ". Keep one; tokens from a provider and tokens you sign yourself need two authenticators.");
            }
            if (secret != null && secret.length() < 32) {
                throw new IllegalStateException("JwtAuthenticator needs a secret of at least 32 characters. Set it from"
                    + " config, for example auth.jwt-secret: ${JWT_SECRET}, and put a long random value in .env.");
            }
            if (leewaySeconds < 0) {
                throw new IllegalStateException("leewaySeconds can't be negative. Use 0 for no clock skew, or a few seconds.");
            }
            boolean symmetric = secret != null;
            Set<JwtAlgorithm> accepted = algorithms != null ? algorithms : symmetric ? EnumSet.of(JwtAlgorithm.HS256)
                : EnumSet.complementOf(EnumSet.of(JwtAlgorithm.HS256));
            for (JwtAlgorithm a : accepted) {
                if ((a.family() == JwtAlgorithm.Family.HMAC) != symmetric) {
                    throw new IllegalStateException(a + " can't be used with " + sources.getFirst() + ": "
                        + (symmetric ? "a secret only signs HS256" : "HS256 needs a secret, and accepting it with public keys"
                        + " would let anyone who knows the public key forge tokens") + ".");
                }
            }
            if (!symmetric && audience == null && !anyAudience) {
                throw new IllegalStateException("JwtAuthenticator with " + sources.getFirst() + " needs audience(...), the"
                    + " API's name in the token's aud claim (auth.audience), so tokens issued for other APIs are refused."
                    + " If the provider issues tokens for this API only, call anyAudience().");
            }
            if (publicKey != null && accepted.stream().noneMatch(a -> a.accepts(publicKey))) {
                throw new IllegalStateException("The public key doesn't fit " + names(accepted) + ". Use an RSA key of 2048"
                    + " bits or more, or an EC key on P-256, P-384 or P-521.");
            }
            HttpClient client = http != null ? http : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
            Keys keys = secret != null ? new FixedKey(Jwt.secretKey(secret), clock)
                : publicKey != null ? new FixedKey(publicKey, clock)
                : issuerUri != null ? new KeySet(Jwks.discovered(issuerUri, client, keysRefresh, clock))
                : new KeySet(Jwks.at(jwksUri, client, keysRefresh, clock));
            if (keys instanceof FixedKey fixed && config != null) {
                watch(fixed, accepted);
            }
            return new JwtAuthenticator(this, keys, java.util.Collections.unmodifiableSet(EnumSet.copyOf(accepted)));
        }

        /**
         * Takes a rotated {@code <prefix>.jwt-secret} or {@code .public-key} from a reload. The
         * previous key is accepted for {@code <prefix>.rotation-overlap} (default an hour, the
         * longest access token marlin-accounts issues).
         */
        private void watch(FixedKey fixed, Set<JwtAlgorithm> accepted) {
            boolean symmetric = secret != null;
            String key = prefix + (symmetric ? ".jwt-secret" : ".public-key");
            config.watch(List.of(key), new dev.blackmarlin.core.config.ConfigChange() {
                @Override
                public void check(Config fresh) {
                    next(fresh);
                }

                @Override
                public void apply(Config fresh) {
                    fixed.rotate(next(fresh), fresh.getDuration(prefix + ".rotation-overlap", Duration.ofHours(1)));
                }

                private Key next(Config fresh) {
                    String text = fresh.get(key).filter(v -> !v.isBlank()).orElseThrow(() -> new IllegalStateException(
                        key + " is now empty, and tokens can't be checked without a key. Set the new key, or restart to change"
                            + " how tokens are checked"));
                    if (symmetric) {
                        if (text.length() < 32) {
                            throw new IllegalStateException("JwtAuthenticator needs a secret of at least 32 characters, and the new "
                                + key + " has " + text.length() + ". Set a long random value");
                        }
                        return Jwt.secretKey(text);
                    }
                    PublicKey next = pem(text);
                    if (accepted.stream().noneMatch(a -> a.accepts(next))) {
                        throw new IllegalStateException("the new " + key + " doesn't fit " + names(accepted) + ". Use the same key"
                            + " type as before, or restart to change the algorithms");
                    }
                    return next;
                }
            });
        }

        private static PublicKey pem(String pem) {
            String body = pem.replaceAll("-----(BEGIN|END) PUBLIC KEY-----", "").replaceAll("\\s", "");
            byte[] der;
            try {
                der = Base64.getDecoder().decode(body);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("The public key isn't PEM. Pass the text between -----BEGIN PUBLIC KEY-----"
                    + " and -----END PUBLIC KEY-----, those lines included.");
            }
            for (String type : List.of("RSA", "EC")) {
                try {
                    return KeyFactory.getInstance(type).generatePublic(new X509EncodedKeySpec(der));
                } catch (java.security.GeneralSecurityException ignored) {
                    // try the next key type
                }
            }
            throw new IllegalArgumentException("The public key is neither an RSA nor an EC key in X.509 (BEGIN PUBLIC KEY)"
                + " form. Convert it with `openssl pkey -pubin -in key.pem`.");
        }
    }
}
