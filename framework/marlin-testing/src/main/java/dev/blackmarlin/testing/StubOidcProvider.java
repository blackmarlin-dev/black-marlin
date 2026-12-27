package dev.blackmarlin.testing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * An OpenID Connect provider for tests: discovery, keys, and a token endpoint that checks the
 * code, redirect URI, client and PKCE verifier like a real one, and answers with a signed ID token.
 * Point a provider's {@code issuer-uri} at {@link #issuer()}, start the sign-in, then play the user:
 *
 * <pre>{@code
 * try (StubOidcProvider idp = StubOidcProvider.start()) {
 *     // marlin.oauth2.providers.acme.issuer-uri = idp.issuer()
 *     TestResponse start = client.get("/auth/oauth2/acme");
 *     String callback = idp.approve(start.header("Location").orElseThrow(),
 *         idp.user("user-1").email("ada@example.com"));
 *     // GET the callback's path and query with the cookie start set
 * }
 * }</pre>
 */
public final class StubOidcProvider implements AutoCloseable {

    /** The user who signs in at the provider, and the ID token's claims. */
    public static final class User {
        private final String subject;
        private final Map<String, Object> claims = new LinkedHashMap<>();

        private User(String subject) {
            this.subject = subject;
        }

        /** A verified email. */
        public User email(String email) {
            claims.put("email", email);
            claims.put("email_verified", true);
            return this;
        }

        /** An email the provider doesn't vouch for. */
        public User unverifiedEmail(String email) {
            claims.put("email", email);
            claims.put("email_verified", false);
            return this;
        }

        public User name(String name) {
            claims.put("name", name);
            return this;
        }

        /** Any claim, which replaces the provider's own: such as a wrong {@code nonce} or {@code aud}, to test refusals. */
        public User claim(String name, Object value) {
            claims.put(name, value);
            return this;
        }
    }

    /** A code handed out by {@link #approve}, waiting to be exchanged. */
    private record Grant(String clientId, String redirectUri, String challenge, String nonce, User user) {
    }

    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final HttpServer server;
    private final KeyPair keys;
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private final List<Map<String, String>> tokenRequests = new CopyOnWriteArrayList<>();

    private StubOidcProvider(HttpServer server) {
        this.server = server;
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            this.keys = generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Starts the provider on a free port of 127.0.0.1. */
    public static StubOidcProvider start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            StubOidcProvider stub = new StubOidcProvider(server);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", stub::handle);
            server.start();
            return stub;
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't start the stub OIDC provider on 127.0.0.1: " + e.getMessage(), e);
        }
    }

    /** The issuer, such as {@code http://127.0.0.1:53124}: set it as the provider's issuer-uri. */
    public String issuer() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** A user to sign in as, with this provider id ({@code sub}). */
    public User user(String subject) {
        return new User(subject);
    }

    /**
     * The user approves the sign-in the app redirected to: returns the callback address the
     * provider sends the browser to, with {@code code} and {@code state}.
     */
    public String approve(String authorizationUrl, User user) {
        Map<String, String> q = query(authorizationUrl);
        for (String required : List.of("client_id", "redirect_uri", "state", "code_challenge", "nonce")) {
            if (!q.containsKey(required)) {
                throw new AssertionError("The sign-in address has no " + required + ": " + authorizationUrl);
            }
        }
        if (!"S256".equals(q.get("code_challenge_method"))) {
            throw new AssertionError("The sign-in doesn't use PKCE with S256: " + authorizationUrl);
        }
        String code = random();
        grants.put(code, new Grant(q.get("client_id"), q.get("redirect_uri"), q.get("code_challenge"), q.get("nonce"), user));
        return q.get("redirect_uri") + "?code=" + code + "&state=" + encode(q.get("state"));
    }

    /** The user declines: the callback address with {@code error=access_denied}. */
    public String deny(String authorizationUrl) {
        Map<String, String> q = query(authorizationUrl);
        return q.get("redirect_uri") + "?error=access_denied&state=" + encode(q.get("state"));
    }

    /**
     * An access token for an API, as the provider would issue one to a client calling it: signed
     * with the key at {@code /jwks}, with {@code iss}, {@code sub}, {@code aud}, {@code iat}, an
     * {@code exp} ten minutes ahead, and the user's claims, such as roles or permissions. An app
     * whose {@code auth.issuer-uri} is {@link #issuer()} and whose {@code auth.audience} is
     * {@code audience} accepts it:
     *
     * <pre>{@code
     * String token = idp.accessToken(idp.user("auth0|ada").claim("permissions", List.of("read:notes")),
     *     "https://api.example.com");
     * client.withHeader("Authorization", "Bearer " + token).get("/notes");
     * }</pre>
     *
     * @param user     the caller; {@link User#claim} adds or replaces claims, such as a past {@code exp}
     * @param audience the API's identifier, as the app's {@code auth.audience}
     * @return a signed RS256 token
     */
    public String accessToken(User user, String audience) {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer());
        claims.put("sub", user.subject);
        claims.put("aud", audience);
        claims.put("iat", now);
        claims.put("exp", now + 600);
        claims.putAll(user.claims);
        return sign(claims);
    }

    /** The form of each token request, oldest first. */
    public List<Map<String, String>> tokenRequests() {
        return List.copyOf(tokenRequests);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            switch (exchange.getRequestMethod() + " " + path) {
                case "GET /.well-known/openid-configuration" -> reply(exchange, 200, Map.of("issuer", issuer(),
                    "authorization_endpoint", issuer() + "/authorize", "token_endpoint", issuer() + "/token",
                    "jwks_uri", issuer() + "/jwks", "response_types_supported", List.of("code"),
                    "subject_types_supported", List.of("public"), "id_token_signing_alg_values_supported", List.of("RS256"),
                    "code_challenge_methods_supported", List.of("S256")));
                case "GET /jwks" -> reply(exchange, 200, Map.of("keys", List.of(jwk())));
                case "POST /token" -> token(exchange);
                default -> reply(exchange, 404, Map.of("error", "not_found", "error_description",
                    "The stub provider serves discovery, /jwks and /token. Use approve() for the sign-in page."));
            }
        } catch (IOException e) {
            // the client went away
        }
    }

    private void token(HttpExchange exchange) throws IOException {
        Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        tokenRequests.add(form);
        Grant grant = grants.remove(form.getOrDefault("code", ""));
        String clientId = form.get("client_id");
        if (clientId == null) {
            clientId = basicClientId(exchange.getRequestHeaders().getFirst("Authorization"));
        }
        if (grant == null || !"authorization_code".equals(form.get("grant_type")) || !grant.clientId().equals(clientId)
            || !grant.redirectUri().equals(form.get("redirect_uri"))
            || !grant.challenge().equals(s256(form.getOrDefault("code_verifier", "")))) {
            reply(exchange, 400, Map.of("error", "invalid_grant"));
            return;
        }
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer());
        claims.put("aud", grant.clientId());
        claims.put("sub", grant.user().subject);
        claims.put("iat", now);
        claims.put("exp", now + 300);
        claims.put("nonce", grant.nonce());
        claims.putAll(grant.user().claims);
        reply(exchange, 200, Map.of("access_token", random(), "token_type", "Bearer", "expires_in", 300,
            "id_token", sign(claims)));
    }

    private static String basicClientId(String header) {
        if (header == null || !header.startsWith("Basic ")) {
            return null;
        }
        String pair = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
        return URLDecoder.decode(pair.substring(0, pair.indexOf(':')), StandardCharsets.UTF_8);
    }

    private String sign(Map<String, Object> claims) {
        String input = URL.encodeToString(Json.writeBytes(Map.of("alg", "RS256", "kid", "stub-1", "typ", "JWT"))) + "."
            + URL.encodeToString(Json.writeBytes(claims));
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(keys.getPrivate());
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> jwk() {
        RSAPublicKey key = (RSAPublicKey) keys.getPublic();
        return Map.of("kty", "RSA", "kid", "stub-1", "use", "sig", "alg", "RS256",
            "n", URL.encodeToString(unsigned(key.getModulus())), "e", URL.encodeToString(unsigned(key.getPublicExponent())));
    }

    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    private static String s256(String verifier) {
        try {
            return URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = Json.writeBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static Map<String, String> query(String url) {
        return parse(URI.create(url).getRawQuery());
    }

    private static Map<String, String> parse(String encoded) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (encoded == null || encoded.isEmpty()) {
            return fields;
        }
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            fields.put(key, eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return fields;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String random() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return URL.encodeToString(bytes);
    }
}
