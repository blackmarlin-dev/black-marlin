package dev.blackmarlin.client;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Access tokens from the OAuth2 client credentials grant, for calling another service as this
 * one: fetched from the token endpoint, cached until a minute before they expire, and fetched by
 * one caller while others wait. An {@link HttpClient} or {@link Http} with
 * {@code marlin.clients.<name>.oauth2.*} settings sends them on its own:
 *
 * <pre>{@code
 * marlin.clients.billing:
 *   url: https://billing.internal
 *   oauth2:
 *     token-uri: https://id.acme.dev/oauth/token     # or issuer-uri, discovered
 *     client-id: orders-api
 *     client-secret: ${BILLING_CLIENT_SECRET}
 *     scope: invoices:write
 * }</pre>
 *
 * <p>Use it directly for other calls: {@code tokens.token()} returns a current access token.
 */
public final class OAuth2Tokens {

    /** How the client proves who it is to the token endpoint. */
    public enum AuthMethod {
        /** The id and secret in a Basic {@code Authorization} header (RFC 6749's default). */
        CLIENT_SECRET_BASIC,
        /** The id and secret as form fields. */
        CLIENT_SECRET_POST,
        /** A JWT signed with the client's private key (RFC 7523), for providers that disallow shared secrets. */
        PRIVATE_KEY_JWT
    }

    /** A token and when it stops being used: a minute before it expires. */
    private record Cached(String token, Instant refreshAt) {
    }

    private static final Duration EARLY = Duration.ofSeconds(60);

    private final String name;
    private final Http http;
    private final String issuerUri;
    // Discovered from issuerUri on the first fetch, so startup doesn't wait for the provider.
    private volatile String tokenUri;
    private final String clientId;
    private volatile String clientSecret;
    private final PrivateKey privateKey;
    private final AuthMethod authMethod;
    private final String scope;
    private final String audience;
    private final Clock clock;
    private final ReentrantLock fetching = new ReentrantLock();
    private volatile Cached cached;

    private OAuth2Tokens(Builder b) {
        this.name = b.name;
        this.http = b.http != null ? b.http : Http.builder().name(b.name == null ? null : b.name + ".oauth2").build();
        this.tokenUri = b.tokenUri;
        this.issuerUri = b.issuerUri;
        this.clientId = b.clientId;
        this.clientSecret = b.clientSecret;
        this.privateKey = b.privateKey;
        this.authMethod = b.authMethod != null ? b.authMethod
            : b.privateKey != null ? AuthMethod.PRIVATE_KEY_JWT : AuthMethod.CLIENT_SECRET_BASIC;
        this.scope = b.scope;
        this.audience = b.audience;
        this.clock = b.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * The tokens for {@code marlin.clients.<client>.oauth2.*}, or empty when the client has no
     * {@code oauth2} settings. A rotated {@code client-secret} is used from the next fetch, and the
     * cached token is dropped.
     */
    public static Optional<OAuth2Tokens> fromConfig(Config config, String client) {
        return fromConfig(config, "marlin.clients.", client);
    }

    /**
     * The tokens for {@code <prefix><client>.oauth2.*}, such as {@code marlin.grpc.clients.} for
     * marlin-grpc's channels; empty when there are no {@code oauth2} settings.
     */
    public static Optional<OAuth2Tokens> fromConfig(Config config, String prefix, String client) {
        String p = prefix + client + ".oauth2.";
        Optional<String> clientId = config.get(p + "client-id").filter(v -> !v.isBlank());
        if (clientId.isEmpty()) {
            boolean partly = config.keys().stream().anyMatch(k -> k.startsWith(p) && config.get(k).filter(v -> !v.isBlank()).isPresent());
            if (partly) {
                throw new ConfigException(p + "client-id isn't set, but other " + p + "* settings are. Set the client id the"
                    + " identity provider gave this service, or remove the oauth2 settings.");
            }
            return Optional.empty();
        }
        Builder b = builder().name(client).clientId(clientId.get());
        Optional<String> tokenUri = config.get(p + "token-uri").filter(v -> !v.isBlank());
        Optional<String> issuer = config.get(p + "issuer-uri").filter(v -> !v.isBlank());
        if (tokenUri.isEmpty() && issuer.isEmpty()) {
            throw new ConfigException("The " + client + " client has oauth2 settings but no token endpoint. Set " + p
                + "token-uri, such as https://id.example.com/oauth/token, or " + p + "issuer-uri to discover it.");
        }
        tokenUri.ifPresent(b::tokenUri);
        issuer.ifPresent(b::issuerUri);
        config.get(p + "client-secret").filter(v -> !v.isBlank()).ifPresent(b::clientSecret);
        config.get(p + "private-key").filter(v -> !v.isBlank()).ifPresent(b::privateKey);
        config.get(p + "scope").filter(v -> !v.isBlank()).ifPresent(b::scope);
        config.get(p + "audience").filter(v -> !v.isBlank()).ifPresent(b::audience);
        config.get(p + "auth-method").filter(v -> !v.isBlank()).ifPresent(v -> {
            try {
                b.authMethod(AuthMethod.valueOf(v.strip().toUpperCase(java.util.Locale.ROOT).replace('-', '_')));
            } catch (IllegalArgumentException e) {
                throw new ConfigException(p + "auth-method is " + v + ". Use client-secret-basic, client-secret-post or"
                    + " private-key-jwt.");
            }
        });
        OAuth2Tokens tokens = b.build();
        config.watch(java.util.List.of(p + "client-secret"), new dev.blackmarlin.core.config.ConfigChange() {
            @Override
            public void apply(Config fresh) {
                tokens.clientSecret = fresh.get(p + "client-secret").orElse(null);
                tokens.cached = null;
            }
        });
        return Optional.of(tokens);
    }

    /** A current access token, fetched when there is none or it expires within a minute. */
    public String token() {
        Cached current = cached;
        if (current != null && clock.instant().isBefore(current.refreshAt())) {
            return current.token();
        }
        fetching.lock();
        try {
            current = cached;
            if (current != null && clock.instant().isBefore(current.refreshAt())) {
                return current.token();
            }
            Cached fresh = fetch();
            cached = fresh;
            return fresh.token();
        } finally {
            fetching.unlock();
        }
    }

    /**
     * Drops {@code token} if it's still the cached one, so the next call fetches another: for a
     * service that answered 401 although the token hadn't expired.
     */
    public void invalidate(String token) {
        Cached current = cached;
        if (current != null && current.token().equals(token)) {
            cached = null;
        }
    }

    /** The interceptor that sends the token, and fetches a new one once when the service answers 401. */
    public Interceptor interceptor() {
        return (request, chain) -> {
            String token = token();
            Response response = chain.proceed(request.header("Authorization", "Bearer " + token));
            if (response.status() != 401) {
                return response;
            }
            response.close();
            invalidate(token);
            return chain.proceed(request.header("Authorization", "Bearer " + token()));
        };
    }

    private Cached fetch() {
        if (tokenUri == null) {
            tokenUri = discover(http, issuerUri);
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        if (scope != null) {
            form.put("scope", scope);
        }
        if (audience != null) {
            form.put("audience", audience);
        }
        Call call = http.post(tokenUri).accept("application/json");
        switch (authMethod) {
            case CLIENT_SECRET_BASIC -> call.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                (formEncode(clientId) + ":" + formEncode(requireSecret())).getBytes(StandardCharsets.UTF_8)));
            case CLIENT_SECRET_POST -> {
                form.put("client_id", clientId);
                form.put("client_secret", requireSecret());
            }
            case PRIVATE_KEY_JWT -> {
                form.put("client_id", clientId);
                form.put("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
                form.put("client_assertion", assertion());
            }
        }
        Response response = call.form(form).send();
        Map<?, ?> body = response.json(Map.class);
        Object token = body.get("access_token");
        if (!(token instanceof String access) || access.isBlank()) {
            throw new IllegalStateException("The token endpoint " + tokenUri + " answered without an access_token. Check that"
                + " it supports the client credentials grant for " + clientId + ".");
        }
        long expiresIn = body.get("expires_in") instanceof Number n ? n.longValue() : 300;
        Duration lifetime = Duration.ofSeconds(expiresIn);
        // Short-lived tokens are refreshed halfway instead of a minute early.
        Duration early = lifetime.compareTo(EARLY.multipliedBy(2)) < 0 ? lifetime.dividedBy(2) : EARLY;
        return new Cached(access, clock.instant().plus(lifetime).minus(early));
    }

    private String requireSecret() {
        String secret = clientSecret;
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("The " + (name == null ? "" : name + " ") + "client sends its secret, but"
                + " none is set. Set marlin.clients." + (name == null ? "<name>" : name) + ".oauth2.client-secret, or"
                + " private-key for private_key_jwt.");
        }
        return secret;
    }

    /** A JWT for private_key_jwt: issued by and about the client, for the token endpoint, valid a minute. */
    private String assertion() {
        if (privateKey == null) {
            throw new IllegalStateException("private_key_jwt needs the client's private key: set marlin.clients."
                + (name == null ? "<name>" : name) + ".oauth2.private-key to a PKCS#8 PEM.");
        }
        boolean ec = privateKey instanceof ECPrivateKey;
        long now = clock.instant().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", clientId);
        claims.put("sub", clientId);
        claims.put("aud", tokenUri);
        claims.put("jti", UUID.randomUUID().toString());
        claims.put("iat", now);
        claims.put("exp", now + 60);
        Base64.Encoder url = Base64.getUrlEncoder().withoutPadding();
        String signingInput = url.encodeToString(Json.write(Map.of("alg", ec ? "ES256" : "RS256", "typ", "JWT"))
            .getBytes(StandardCharsets.UTF_8)) + "." + url.encodeToString(Json.write(claims).getBytes(StandardCharsets.UTF_8));
        try {
            Signature signature = Signature.getInstance(ec ? "SHA256withECDSAinP1363Format" : "SHA256withRSA");
            signature.initSign(privateKey);
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + url.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Signing the client assertion failed: " + e.getMessage(), e);
        }
    }

    private static String discover(Http http, String issuer) {
        String root = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        Map<?, ?> document = http.get(root + "/.well-known/openid-configuration").json(Map.class);
        if (!(document.get("token_endpoint") instanceof String endpoint)) {
            throw new IllegalStateException(root + "/.well-known/openid-configuration has no token_endpoint. Set token-uri"
                + " instead of issuer-uri.");
        }
        return endpoint;
    }

    /** RFC 6749 encodes the id and secret before Basic. */
    private static String formEncode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public static final class Builder {
        private String name;
        private Http http;
        private String tokenUri;
        private String issuerUri;
        private String clientId;
        private String clientSecret;
        private PrivateKey privateKey;
        private AuthMethod authMethod;
        private String scope;
        private String audience;
        private Clock clock = Clock.systemUTC();

        private Builder() {
        }

        /** The client's name, for messages. */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder tokenUri(String uri) {
            this.tokenUri = uri;
            return this;
        }

        /** The provider's issuer; the token endpoint comes from its discovery document. */
        public Builder issuerUri(String uri) {
            this.issuerUri = uri;
            return this;
        }

        public Builder clientId(String id) {
            this.clientId = id;
            return this;
        }

        public Builder clientSecret(String secret) {
            this.clientSecret = secret;
            return this;
        }

        /** The client's private key, RSA or EC (P-256), as PKCS#8 PEM, for private_key_jwt. */
        public Builder privateKey(String pem) {
            String base64 = pem.replaceAll("-----(BEGIN|END) PRIVATE KEY-----", "").replaceAll("\\s", "");
            byte[] der;
            try {
                der = Base64.getDecoder().decode(base64);
            } catch (IllegalArgumentException e) {
                throw new ConfigException("The OAuth2 private key isn't a PEM. Use a PKCS#8 key: -----BEGIN PRIVATE KEY-----.");
            }
            for (String algorithm : new String[] {"RSA", "EC"}) {
                try {
                    this.privateKey = KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
                    return this;
                } catch (GeneralSecurityException e) {
                    // try the next algorithm
                }
            }
            throw new ConfigException("The OAuth2 private key is neither RSA nor EC in PKCS#8. Convert it with"
                + " `openssl pkcs8 -topk8 -nocrypt -in key.pem`.");
        }

        public Builder privateKey(PrivateKey key) {
            this.privateKey = key;
            return this;
        }

        public Builder authMethod(AuthMethod method) {
            this.authMethod = method;
            return this;
        }

        /** Space-separated scopes to ask for. */
        public Builder scope(String scope) {
            this.scope = scope;
            return this;
        }

        /** The audience to ask for, for providers such as Auth0 that want one. */
        public Builder audience(String audience) {
            this.audience = audience;
            return this;
        }

        /** The client that calls the token endpoint, such as one with mTLS settings. */
        public Builder http(Http http) {
            this.http = http;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        public OAuth2Tokens build() {
            if (clientId == null || clientId.isBlank()) {
                throw new IllegalStateException("OAuth2Tokens needs a client id: .clientId(\"orders-api\").");
            }
            if (tokenUri == null && issuerUri == null) {
                throw new IllegalStateException("OAuth2Tokens needs .tokenUri(...) or .issuerUri(...).");
            }
            if (clientSecret == null && privateKey == null) {
                throw new IllegalStateException("OAuth2Tokens for " + clientId + " needs .clientSecret(...) or"
                    + " .privateKey(...).");
            }
            return new OAuth2Tokens(this);
        }
    }
}
