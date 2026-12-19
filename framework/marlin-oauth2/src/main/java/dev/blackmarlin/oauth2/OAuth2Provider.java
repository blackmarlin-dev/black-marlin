package dev.blackmarlin.oauth2;

import dev.blackmarlin.client.Http;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigChange;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.security.JwtAuthenticator;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * An identity provider users sign in with: {@code google}, {@code microsoft}, {@code gitlab},
 * {@code github}, or any OpenID Connect issuer by its {@code issuer-uri}. Built from
 * {@code marlin.oauth2.providers.<name>.*}:
 *
 * <pre>{@code
 * marlin.oauth2.providers:
 *   google:
 *     client-id: ${GOOGLE_CLIENT_ID}
 *     client-secret: ${GOOGLE_CLIENT_SECRET}
 *   keycloak:                      # any OIDC issuer
 *     issuer-uri: https://id.acme.dev/realms/acme
 *     client-id: acme-web
 *     client-secret: ${KEYCLOAK_CLIENT_SECRET}
 * }</pre>
 *
 * OIDC providers' endpoints and keys come from the issuer's discovery document, read at the first
 * sign-in. ID tokens are checked for signature, issuer, audience, expiry and nonce. An email is
 * passed on only when the provider marks it verified: {@code email_verified}, Microsoft's
 * {@code xms_edov} (an optional claim to turn on in the app registration), or GitHub's primary
 * verified email.
 */
public final class OAuth2Provider {

    /** How the provider says who signed in. */
    public enum Kind {
        /** OpenID Connect: an ID token signed by the provider. */
        OIDC,
        /** GitHub, which isn't OIDC: its user API, called with the access token. */
        GITHUB
    }

    /** Where an OIDC provider's endpoints are, from discovery or settings. */
    private record Endpoints(String authorization, String token, String jwks, String issuer) {
    }

    private final String name;
    private final Kind kind;
    private final String clientId;
    private volatile String clientSecret;
    private final String scope;
    private final String issuerUri;
    private final String authorizationUri;
    private final String tokenUri;
    private final String jwksUri;
    private final String userUri;
    private final String emailsUri;
    private final List<String> issuerAliases;
    private final Http http;
    private volatile Endpoints endpoints;
    private volatile JwtAuthenticator idTokens;

    private OAuth2Provider(Builder b) {
        this.name = b.name;
        this.kind = b.kind;
        this.clientId = b.clientId;
        this.clientSecret = b.clientSecret;
        this.scope = b.scope;
        this.issuerUri = b.issuerUri;
        this.authorizationUri = b.authorizationUri;
        this.tokenUri = b.tokenUri;
        this.jwksUri = b.jwksUri;
        this.userUri = b.userUri;
        this.emailsUri = b.emailsUri;
        this.issuerAliases = List.copyOf(b.issuerAliases);
        this.http = b.http != null ? b.http : Http.builder().name("oauth2." + b.name).build();
    }

    /**
     * A provider by name. {@code google}, {@code microsoft}, {@code gitlab} and {@code github}
     * know their endpoints; other names need {@link Builder#issuerUri}.
     */
    public static Builder builder(String name) {
        return new Builder(name);
    }

    /**
     * The provider named {@code name} from {@code marlin.oauth2.providers.<name>.*}: client-id,
     * client-secret, and optionally issuer-uri, tenant (Microsoft), scope, type (oidc or github),
     * and authorization-uri, token-uri, jwks-uri, user-uri, emails-uri to override endpoints (such
     * as GitHub Enterprise's). A rotated client-secret is used from the next sign-in.
     */
    public static OAuth2Provider fromConfig(Config config, String name) {
        String p = "marlin.oauth2.providers." + name + ".";
        Builder b = builder(name);
        b.clientId(config.get(p + "client-id").filter(v -> !v.isBlank()).orElseThrow(() -> new ConfigException(p
            + "client-id isn't set. Set the client id from the provider's developer console, or remove the " + name
            + " provider.")));
        config.get(p + "client-secret").filter(v -> !v.isBlank()).ifPresent(b::clientSecret);
        config.get(p + "tenant").filter(v -> !v.isBlank()).ifPresent(b::tenant);
        config.get(p + "issuer-uri").filter(v -> !v.isBlank()).ifPresent(b::issuerUri);
        config.get(p + "scope").filter(v -> !v.isBlank()).ifPresent(b::scope);
        config.get(p + "authorization-uri").filter(v -> !v.isBlank()).ifPresent(b::authorizationUri);
        config.get(p + "token-uri").filter(v -> !v.isBlank()).ifPresent(b::tokenUri);
        config.get(p + "jwks-uri").filter(v -> !v.isBlank()).ifPresent(b::jwksUri);
        config.get(p + "user-uri").filter(v -> !v.isBlank()).ifPresent(b::userUri);
        config.get(p + "emails-uri").filter(v -> !v.isBlank()).ifPresent(b::emailsUri);
        config.get(p + "type").filter(v -> !v.isBlank()).ifPresent(v -> {
            try {
                b.kind(Kind.valueOf(v.strip().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new ConfigException(p + "type is " + v + ". Use oidc, or github for GitHub and GitHub Enterprise.");
            }
        });
        OAuth2Provider provider;
        try {
            provider = b.build();
        } catch (IllegalStateException e) {
            throw new ConfigException(e.getMessage());
        }
        config.watch(List.of(p + "client-secret"), new ConfigChange() {
            @Override
            public void apply(Config fresh) {
                provider.clientSecret = fresh.get(p + "client-secret").orElse(null);
            }
        });
        return provider;
    }

    public String name() {
        return name;
    }

    public Kind kind() {
        return kind;
    }

    public String clientId() {
        return clientId;
    }

    /** The provider's sign-in page for this attempt, with PKCE (S256), state and, for OIDC, nonce. */
    String authorizationUrl(String redirectUri, String state, String codeChallenge, String nonce) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", clientId);
        params.put("redirect_uri", redirectUri);
        params.put("scope", scope);
        params.put("state", state);
        params.put("code_challenge", codeChallenge);
        params.put("code_challenge_method", "S256");
        String base;
        if (kind == Kind.OIDC) {
            params.put("nonce", nonce);
            base = endpoints().authorization();
        } else {
            base = authorizationUri;
        }
        StringBuilder url = new StringBuilder(base).append(base.contains("?") ? '&' : '?');
        params.forEach((k, v) -> url.append(k).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)).append('&'));
        url.setLength(url.length() - 1);
        return url.toString();
    }

    /**
     * Exchanges the authorization code and checks the answer: the ID token's signature, issuer,
     * audience, expiry and nonce, or GitHub's user API.
     *
     * @throws IllegalStateException saying what the provider got wrong
     */
    ProviderIdentity identify(String code, String redirectUri, String verifier, String nonce) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        form.put("code_verifier", verifier);
        form.put("client_id", clientId);
        form.put("client_secret", requireSecret());
        return kind == Kind.OIDC ? oidc(form, nonce) : github(form);
    }

    private ProviderIdentity oidc(Map<String, String> form, String nonce) {
        Endpoints e = endpoints();
        Map<?, ?> answer = http.post(e.token()).accept("application/json").form(form).json(Map.class);
        if (!(answer.get("id_token") instanceof String idToken) || idToken.isBlank()) {
            throw new IllegalStateException(name + "'s token endpoint answered without an id_token. Check that the"
                + " provider's scope includes openid (marlin.oauth2.providers." + name + ".scope).");
        }
        Map<String, Object> claims = verifier(e).verify(idToken);
        Object iss = claims.get("iss");
        String expected = e.issuer().replace("{tenantid}", String.valueOf(claims.get("tid")));
        if (!expected.equals(iss) && !issuerAliases.contains(iss)) {
            throw new IllegalStateException(name + "'s ID token was issued by " + iss + ", not " + expected + ".");
        }
        if (!(claims.get("nonce") instanceof String got)
            || !MessageDigest.isEqual(got.getBytes(StandardCharsets.UTF_8), nonce.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalStateException(name + "'s ID token doesn't carry the nonce this sign-in sent, so it may be replayed.");
        }
        if (claims.get("aud") instanceof List<?> audiences && audiences.size() > 1 && !clientId.equals(claims.get("azp"))) {
            throw new IllegalStateException(name + "'s ID token is for several clients and its azp isn't " + clientId + ".");
        }
        boolean verified = isTrue(claims.get("email_verified")) || isTrue(claims.get("xms_edov"));
        String email = verified && claims.get("email") instanceof String s && !s.isBlank() ? s : null;
        String displayName = claims.get("name") instanceof String s ? s : null;
        return new ProviderIdentity(name, claims.get("sub").toString(), email, displayName, claims);
    }

    private ProviderIdentity github(Map<String, String> form) {
        form.remove("grant_type");
        Map<?, ?> answer = http.post(tokenUri).accept("application/json").form(form).json(Map.class);
        // GitHub answers 200 with an error field for a bad code.
        if (answer.get("error") != null || !(answer.get("access_token") instanceof String access)) {
            throw new IllegalStateException(name + " refused the code: " + answer.get("error") + " "
                + Objects.toString(answer.get("error_description"), ""));
        }
        Map<?, ?> user = http.get(userUri).header("Authorization", "Bearer " + access)
            .accept("application/vnd.github+json").json(Map.class);
        if (!(user.get("id") instanceof Number id)) {
            throw new IllegalStateException(name + "'s user API answered without an id.");
        }
        List<?> emails = http.get(emailsUri).header("Authorization", "Bearer " + access)
            .accept("application/vnd.github+json").json(List.class);
        String email = null;
        for (Object entry : emails) {
            if (entry instanceof Map<?, ?> m && isTrue(m.get("primary")) && isTrue(m.get("verified"))
                && m.get("email") instanceof String s) {
                email = s;
            }
        }
        Map<String, Object> claims = new LinkedHashMap<>();
        user.forEach((k, v) -> claims.put(String.valueOf(k), v));
        String displayName = user.get("name") instanceof String s ? s : user.get("login") instanceof String s ? s : null;
        return new ProviderIdentity(name, String.valueOf(id.longValue()), email, displayName, claims);
    }

    private static boolean isTrue(Object value) {
        return Boolean.TRUE.equals(value) || "true".equals(value);
    }

    private String requireSecret() {
        String secret = clientSecret;
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("The " + name + " provider has no client secret. Set marlin.oauth2.providers."
                + name + ".client-secret from the provider's developer console.");
        }
        return secret;
    }

    /** The endpoints, from settings or, the first time they're needed, the issuer's discovery document. */
    private Endpoints endpoints() {
        Endpoints known = endpoints;
        if (known != null) {
            return known;
        }
        String authorization = authorizationUri;
        String token = tokenUri;
        String jwks = jwksUri;
        String issuer = issuerUri;
        if (authorization == null || token == null || jwks == null) {
            String root = issuerUri.endsWith("/") ? issuerUri.substring(0, issuerUri.length() - 1) : issuerUri;
            Map<?, ?> document = http.get(root + "/.well-known/openid-configuration").accept("application/json").json(Map.class);
            authorization = authorization != null ? authorization : field(document, "authorization_endpoint", root);
            token = token != null ? token : field(document, "token_endpoint", root);
            jwks = jwks != null ? jwks : field(document, "jwks_uri", root);
            issuer = field(document, "issuer", root);
        }
        known = new Endpoints(authorization, token, jwks, issuer);
        endpoints = known;
        return known;
    }

    private static String field(Map<?, ?> document, String key, String root) {
        if (document.get(key) instanceof String value && !value.isBlank()) {
            return value;
        }
        throw new IllegalStateException(root + "/.well-known/openid-configuration has no " + key + ". Check the issuer-uri.");
    }

    private JwtAuthenticator verifier(Endpoints e) {
        JwtAuthenticator verifier = idTokens;
        if (verifier == null) {
            // The issuer is checked here rather than by JwtAuthenticator: Microsoft's names the tenant.
            verifier = JwtAuthenticator.builder().jwksUri(e.jwks()).audience(clientId).build();
            idTokens = verifier;
        }
        return verifier;
    }

    @Override
    public String toString() {
        return "OAuth2Provider[" + name + ", " + kind + "]";
    }

    public static final class Builder {
        private final String name;
        private Kind kind;
        private String clientId;
        private String clientSecret;
        private String scope;
        private String tenant = "common";
        private String issuerUri;
        private String authorizationUri;
        private String tokenUri;
        private String jwksUri;
        private String userUri;
        private String emailsUri;
        private final List<String> issuerAliases = new java.util.ArrayList<>();
        private Http http;

        private Builder(String name) {
            if (name == null || !name.matches("[a-z0-9][a-z0-9-]{0,49}")) {
                throw new IllegalArgumentException("Provider name '" + name + "' must be lower-case letters, digits and"
                    + " '-', such as google or acme-sso: it's part of the callback path.");
            }
            this.name = name;
        }

        public Builder clientId(String id) {
            this.clientId = id;
            return this;
        }

        public Builder clientSecret(String secret) {
            this.clientSecret = secret;
            return this;
        }

        /** Space-separated scopes. Default {@code openid email profile}, or {@code read:user user:email} for GitHub. */
        public Builder scope(String scope) {
            this.scope = scope;
            return this;
        }

        /** Microsoft's tenant: {@code common} (default), {@code organizations}, {@code consumers} or a tenant id. */
        public Builder tenant(String tenant) {
            this.tenant = tenant;
            return this;
        }

        /** The OIDC issuer, whose discovery document gives the endpoints. */
        public Builder issuerUri(String uri) {
            this.issuerUri = uri;
            return this;
        }

        public Builder authorizationUri(String uri) {
            this.authorizationUri = uri;
            return this;
        }

        public Builder tokenUri(String uri) {
            this.tokenUri = uri;
            return this;
        }

        public Builder jwksUri(String uri) {
            this.jwksUri = uri;
            return this;
        }

        /** GitHub: the user API. Default {@code https://api.github.com/user}. */
        public Builder userUri(String uri) {
            this.userUri = uri;
            return this;
        }

        /** GitHub: the emails API. Default {@code https://api.github.com/user/emails}. */
        public Builder emailsUri(String uri) {
            this.emailsUri = uri;
            return this;
        }

        public Builder kind(Kind kind) {
            this.kind = kind;
            return this;
        }

        /** The client that calls the provider, such as one with a proxy. */
        public Builder http(Http http) {
            this.http = http;
            return this;
        }

        public OAuth2Provider build() {
            String p = "marlin.oauth2.providers." + name + ".";
            if (name.equals("apple")) {
                throw new IllegalStateException("Sign in with Apple isn't built yet: it signs its client secret as a JWT and"
                    + " posts the callback, which marlin-oauth2 doesn't do. Remove " + p + "* for now.");
            }
            if (kind == null) {
                kind = name.equals("github") ? Kind.GITHUB : Kind.OIDC;
            }
            if (clientId == null || clientId.isBlank()) {
                throw new IllegalStateException("The " + name + " provider needs a client id: set " + p + "client-id.");
            }
            if (clientSecret == null || clientSecret.isBlank()) {
                throw new IllegalStateException("The " + name + " provider needs a client secret: set " + p
                    + "client-secret from the provider's developer console.");
            }
            if (kind == Kind.GITHUB) {
                boolean enterprise = authorizationUri != null || tokenUri != null;
                authorizationUri = authorizationUri != null ? authorizationUri : "https://github.com/login/oauth/authorize";
                tokenUri = tokenUri != null ? tokenUri : "https://github.com/login/oauth/access_token";
                userUri = userUri != null ? userUri : enterprise ? null : "https://api.github.com/user";
                emailsUri = emailsUri != null ? emailsUri : userUri == null ? null : userUri + "/emails";
                if (userUri == null) {
                    throw new IllegalStateException("The " + name + " provider sets GitHub endpoints, so it needs " + p
                        + "user-uri too, such as https://github.acme.dev/api/v3/user.");
                }
                scope = scope != null ? scope : "read:user user:email";
                return new OAuth2Provider(this);
            }
            if (issuerUri == null) {
                issuerUri = switch (name) {
                    case "google" -> "https://accounts.google.com";
                    case "microsoft" -> "https://login.microsoftonline.com/" + tenant + "/v2.0";
                    case "gitlab" -> "https://gitlab.com";
                    default -> throw new IllegalStateException("The " + name + " provider needs " + p + "issuer-uri, such as"
                        + " https://id.acme.dev/realms/acme; google, microsoft, gitlab and github know theirs.");
                };
            }
            if (name.equals("google")) {
                issuerAliases.add("accounts.google.com");   // Google's ID tokens may name it without the scheme
            }
            scope = scope != null ? scope : "openid email profile";
            if (!(" " + scope + " ").contains(" openid ")) {
                throw new IllegalStateException(p + "scope is '" + scope + "', without openid, so " + name
                    + " won't send an ID token. Add openid.");
            }
            return new OAuth2Provider(this);
        }
    }
}
