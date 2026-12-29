package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.security.tokens.TokensModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** RS256/ES256 tokens, JWKS with rotation, OIDC discovery, and API keys. */
class TokensTest {

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final KeyPair RSA = generate("RSA", 2048);
    private static final KeyPair EC = generateEc();

    /** A clock the tests move forward, to pass the JWKS refetch interval without waiting. */
    private static final class TestClock extends Clock {
        private volatile Instant now = Instant.now();

        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        public Instant instant() {
            return now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }
    }

    /** A pretend identity provider: discovery and JWKS documents the tests can change. */
    private HttpServer provider;
    private String issuer;
    private volatile String discoveredIssuer;
    private final List<Map<String, Object>> published = new ArrayList<>();
    private final AtomicInteger jwksRequests = new AtomicInteger();
    private volatile boolean down;

    @BeforeEach
    void startProvider() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + provider.getAddress().getPort() + "/";
        discoveredIssuer = issuer;
        provider.createContext("/.well-known/openid-configuration", exchange -> reply(exchange,
            Json.write(Map.of("issuer", discoveredIssuer, "jwks_uri", issuer + "jwks"))));
        provider.createContext("/jwks", exchange -> {
            jwksRequests.incrementAndGet();
            if (down) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            reply(exchange, Json.write(Map.of("keys", List.copyOf(published))));
        });
        provider.start();
    }

    @AfterEach
    void stopProvider() {
        provider.stop(0);
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static Map<String, Object> claims(Map<String, Object> extra) {
        Map<String, Object> claims = new HashMap<>(Map.of("sub", "ada", "aud", "orders-api", "roles", List.of("ADMIN"),
            "exp", Instant.now().plusSeconds(600).getEpochSecond()));
        claims.putAll(extra);
        return claims;
    }

    private static TestResponse call(Authenticator authenticator, String token) {
        try (TestApp app = TestApp.builder(TokensModule.class).override(Authenticator.class, authenticator).start()) {
            return app.client().withHeader("Authorization", "Bearer " + token).get("/me");
        }
    }

    @Test
    void rs256WithAPemPublicKey() {
        String pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(RSA.getPublic().getEncoded())
            + "\n-----END PUBLIC KEY-----\n";
        JwtAuthenticator jwt = JwtAuthenticator.builder().publicKey(pem).audience("orders-api").build();
        String token = Jwt.sign(claims(Map.of()), JwtAlgorithm.RS256, RSA.getPrivate(), null);
        TestResponse ok = call(jwt, token);
        assertEquals(200, ok.status(), ok.body());
        assertEquals("ada [ADMIN]", ok.body().replace("\"", ""));

        String other = Jwt.sign(claims(Map.of()), JwtAlgorithm.RS256, generate("RSA", 2048).getPrivate(), null);
        TestResponse forged = call(jwt, other);
        assertEquals(401, forged.status());
        assertTrue(forged.body().contains("its signature doesn't match this app's key"), forged.body());
    }

    @Test
    void es256FromAJwksByKeyId() {
        published.add(ecJwk("ec-1"));
        JwtAuthenticator jwt = JwtAuthenticator.builder().jwksUri(issuer + "jwks").audience("orders-api").build();
        assertEquals(200, call(jwt, Jwt.sign(claims(Map.of()), JwtAlgorithm.ES256, EC.getPrivate(), "ec-1")).status());
    }

    @Test
    void oidcDiscoveryFindsTheKeysAndChecksTheIssuer() {
        published.add(rsaJwk("rsa-1"));
        JwtAuthenticator jwt = JwtAuthenticator.builder().issuerUri(issuer).audience("orders-api").build();
        String good = Jwt.sign(claims(Map.of("iss", issuer)), JwtAlgorithm.RS256, RSA.getPrivate(), "rsa-1");
        assertEquals(200, call(jwt, good).status());

        String elsewhere = Jwt.sign(claims(Map.of("iss", "https://evil.test/")), JwtAlgorithm.RS256, RSA.getPrivate(), "rsa-1");
        assertTrue(call(jwt, elsewhere).body().contains("issuer isn't accepted"));
        String otherApi = Jwt.sign(claims(Map.of("iss", issuer, "aud", "billing-api")), JwtAlgorithm.RS256, RSA.getPrivate(),
            "rsa-1");
        assertTrue(call(jwt, otherApi).body().contains("aud doesn't include orders-api"));
    }

    @Test
    void aDiscoveryDocumentForAnotherIssuerIsRefused() {
        published.add(rsaJwk("rsa-1"));
        discoveredIssuer = "https://someone-else.test/";
        JwtAuthenticator jwt = JwtAuthenticator.builder().issuerUri(issuer).audience("orders-api").build();
        TestResponse response = call(jwt, Jwt.sign(claims(Map.of("iss", issuer)), JwtAlgorithm.RS256, RSA.getPrivate(), "rsa-1"));
        assertEquals(503, response.status());
        assertTrue(response.body().contains("the discovery document's issuer is https://someone-else.test/"), response.body());
        // The issuer ends in a slash; the address in the message has one before .well-known, as fetched.
        assertTrue(response.body().contains("keys at " + issuer + ".well-known/openid-configuration can't"), response.body());
    }

    @Test
    void rotatedKeysAreFetchedWhenATokenNamesANewKeyId() {
        TestClock clock = new TestClock();
        published.add(rsaJwk("old"));
        JwtAuthenticator jwt = JwtAuthenticator.builder().jwksUri(issuer + "jwks").audience("orders-api").clock(clock).build();
        try (TestApp app = TestApp.builder(TokensModule.class).override(Authenticator.class, jwt).start()) {
            var client = app.client();
            String oldToken = Jwt.sign(claims(Map.of()), JwtAlgorithm.RS256, RSA.getPrivate(), "old");
            assertEquals(200, client.withHeader("Authorization", "Bearer " + oldToken).get("/me").status());

            published.clear();
            published.add(ecJwk("new"));
            String newToken = Jwt.sign(claims(Map.of()), JwtAlgorithm.ES256, EC.getPrivate(), "new");
            // Within the refetch interval, an unknown kid doesn't hit the provider again.
            TestResponse tooSoon = client.withHeader("Authorization", "Bearer " + newToken).get("/me");
            assertEquals(401, tooSoon.status());
            assertTrue(tooSoon.body().contains("no known key has kid new"), tooSoon.body());
            assertEquals(1, jwksRequests.get());

            clock.advance(Duration.ofSeconds(31));
            assertEquals(200, client.withHeader("Authorization", "Bearer " + newToken).get("/me").status());
            assertEquals(2, jwksRequests.get());
        }
    }

    @Test
    void aTokenCantSwitchAPublicKeyIntoAnHmacSecret() {
        JwtAuthenticator jwt = JwtAuthenticator.builder().publicKey(RSA.getPublic()).audience("orders-api").build();
        // The classic attack: sign HS256 with the public key's bytes as the secret.
        String publicBytes = new String(RSA.getPublic().getEncoded(), StandardCharsets.ISO_8859_1);
        String attack = Jwt.sign(claims(Map.of()), publicBytes);
        TestResponse response = call(jwt, attack);
        assertEquals(401, response.status());
        assertTrue(response.body().contains("it's signed with HS256, and this API accepts RS256"), response.body());

        String none = B64.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + B64.encodeToString(Json.write(claims(Map.of())).getBytes(StandardCharsets.UTF_8)) + ".";
        assertTrue(call(jwt, none).body().contains("it isn't a signed JWT"));
    }

    @Test
    void anUnreachableProviderIs503AndIsntAskedOnEveryRequest() {
        down = true;
        JwtAuthenticator jwt = JwtAuthenticator.builder().jwksUri(issuer + "jwks").audience("orders-api").build();
        try (TestApp app = TestApp.builder(TokensModule.class).override(Authenticator.class, jwt).start()) {
            String token = Jwt.sign(claims(Map.of()), JwtAlgorithm.RS256, RSA.getPrivate(), "rsa-1");
            for (int i = 0; i < 3; i++) {
                TestResponse response = app.client().withHeader("Authorization", "Bearer " + token).get("/me");
                assertEquals(503, response.status());
                assertTrue(response.body().contains("the identity provider's keys at " + issuer + "jwks can't be fetched"),
                    response.body());
            }
            assertEquals(1, jwksRequests.get());
        }
    }

    @Test
    void theBuilderRefusesUnsafeSetups() {
        String twoSources = assertThrows(IllegalStateException.class, () -> JwtAuthenticator.builder()
            .secret("0123456789-0123456789-0123456789").issuerUri(issuer).audience("a").build()).getMessage();
        assertTrue(twoSources.contains("more than one key source: secret and issuerUri"), twoSources);
        String noAudience = assertThrows(IllegalStateException.class, () -> JwtAuthenticator.builder().issuerUri(issuer)
            .build()).getMessage();
        assertTrue(noAudience.contains("needs audience(...)"), noAudience);
        String hmacWithKey = assertThrows(IllegalStateException.class, () -> JwtAuthenticator.builder()
            .publicKey(RSA.getPublic()).audience("a").algorithms(JwtAlgorithm.HS256).build()).getMessage();
        assertTrue(hmacWithKey.contains("would let anyone who knows the public key forge tokens"), hmacWithKey);
        String weak = assertThrows(IllegalStateException.class, () -> JwtAuthenticator.builder()
            .publicKey(generate("RSA", 1024).getPublic()).audience("a").build()).getMessage();
        assertTrue(weak.contains("Use an RSA key of 2048 bits or more"), weak);
        String none = assertThrows(IllegalStateException.class, () -> JwtAuthenticator.builder().build()).getMessage();
        assertTrue(none.contains("needs a key source: issuerUri(...)"), none);
    }

    @Test
    void apiKeysAreCheckedByHash() {
        ApiKeys.NewKey key = ApiKeys.generate("sk_test_");
        assertTrue(key.key().startsWith("sk_test_") && !key.toString().contains(key.key()));
        ApiKeys.NewKey expired = ApiKeys.generate("");
        ApiKeyAuthenticator apiKeys = ApiKeyAuthenticator.builder()
            .key(key.hash(), Principal.of("billing", "SERVICE"))
            .key(new ApiKey(expired.hash(), Principal.of("old"), Instant.now().minusSeconds(1)))
            .build();
        try (TestApp app = TestApp.builder(TokensModule.class).override(Authenticator.class, apiKeys).start()) {
            TestResponse ok = app.client().withHeader("X-Api-Key", key.key()).get("/me");
            assertEquals(200, ok.status(), ok.body());
            assertEquals("billing [SERVICE]", ok.body().replace("\"", ""));
            assertTrue(app.client().withHeader("X-Api-Key", "guess").get("/me").body().contains("Invalid X-Api-Key."));
            assertTrue(app.client().withHeader("X-Api-Key", expired.key()).get("/me").body().contains("expired"));
            String anonymous = app.client().get("/me").body();
            assertTrue(anonymous.contains("Sign in first: send an X-Api-Key header"), anonymous);
        }
        // The same hash as `printf %s abc | shasum -a 256`.
        assertEquals("sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ApiKeys.hash("abc"));
        String plain = assertThrows(IllegalArgumentException.class, () -> ApiKeyAuthenticator.builder()
            .key(key.key(), Principal.of("x"))).getMessage();
        assertTrue(plain.contains("not the key itself"), plain);
    }

    private static Map<String, Object> rsaJwk(String kid) {
        RSAPublicKey key = (RSAPublicKey) RSA.getPublic();
        return Map.of("kty", "RSA", "kid", kid, "use", "sig", "alg", "RS256", "n", unsigned(key.getModulus()),
            "e", unsigned(key.getPublicExponent()));
    }

    private static Map<String, Object> ecJwk(String kid) {
        ECPublicKey key = (ECPublicKey) EC.getPublic();
        return Map.of("kty", "EC", "kid", kid, "crv", "P-256", "x", coordinate(key.getW().getAffineX()),
            "y", coordinate(key.getW().getAffineY()));
    }

    private static String unsigned(BigInteger n) {
        byte[] bytes = n.toByteArray();
        if (bytes[0] == 0) {
            bytes = java.util.Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return B64.encodeToString(bytes);
    }

    private static String coordinate(BigInteger n) {
        byte[] bytes = n.toByteArray();
        byte[] fixed = new byte[32];
        int copy = Math.min(bytes.length, 32);
        System.arraycopy(bytes, bytes.length - copy, fixed, 32 - copy, copy);
        return B64.encodeToString(fixed);
    }

    private static KeyPair generate(String type, int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(type);
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static KeyPair generateEc() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aRotatedSecretSignsNewTokensWhileOldOnesLastTheOverlap(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String one = "first-secret-0123456789-0123456789";
        String two = "second-secret-0123456789-0123456789";
        java.nio.file.Files.createDirectories(dir.resolve("config"));
        java.nio.file.Path yml = dir.resolve("config/application.yml");
        java.nio.file.Files.writeString(yml, "auth:\n  jwt-secret: " + one + "\n  audience: orders-api\n");
        dev.blackmarlin.core.config.Config config = dev.blackmarlin.core.config.Config.load(dir, new String[0], Map.of(),
            TokensTest.class.getClassLoader());
        var reloader = new dev.blackmarlin.core.config.ConfigReloader(config, new dev.blackmarlin.core.inject.Container());
        TestClock clock = new TestClock();
        JwtAuthenticator jwt = JwtAuthenticator.builder().fromConfig(config, "auth").clock(clock).build();
        Map<String, Object> longLived = Map.of("exp", Instant.now().plus(Duration.ofHours(3)).getEpochSecond());
        String before = Jwt.sign(claims(longLived), one);
        assertEquals(200, call(jwt, before).status());

        java.nio.file.Files.writeString(yml, "auth:\n  jwt-secret: " + two + "\n  audience: orders-api\n");
        var rotated = reloader.reload();
        assertTrue(rotated.applied(), rotated.error());
        assertEquals(List.of("auth.jwt-secret"), rotated.live());
        String after = Jwt.sign(claims(longLived), two);
        assertEquals(200, call(jwt, after).status());
        assertEquals(200, call(jwt, before).status(), "a token signed just before the rotation still works");

        clock.advance(Duration.ofMinutes(61));
        TestResponse old = call(jwt, before);
        assertEquals(401, old.status());
        assertTrue(old.body().contains("its signature doesn't match this app's key"), old.body());
        assertEquals(200, call(jwt, after).status());

        java.nio.file.Files.writeString(yml, "auth:\n  jwt-secret: short\n  audience: orders-api\n");
        var refused = reloader.reload();
        assertEquals("The new auth.jwt-secret didn't work: JwtAuthenticator needs a secret of at least 32 characters, and the"
            + " new auth.jwt-secret has 5. Set a long random value", refused.error());
        assertEquals(200, call(jwt, after).status());
    }

    // ------------------------------------------------------------------ claim paths (ADR 0065, I1)

    private static final String SECRET = "a-test-secret-that-is-long-enough-0123456789";

    private static String keycloakToken() {
        return Jwt.sign(claims(Map.of(
            "roles", List.of(),
            "realm_access", Map.of("roles", List.of("ADMIN", "offline_access")),
            "resource_access", Map.of("orders-api", Map.of("roles", List.of("CLERK"))),
            "https://acme.dev/roles", List.of("AUDITOR"),
            "scope", "openid invoices:read invoices:write")), SECRET);
    }

    @Test
    void rolesComeFromNestedAndNamespacedClaims() {
        JwtAuthenticator jwt = JwtAuthenticator.builder().secret(SECRET).audience("orders-api")
            .rolesClaim("realm_access.roles", "resource_access.orders-api.roles", "https://acme.dev/roles").build();
        TestResponse me = call(jwt, keycloakToken());
        assertEquals(200, me.status(), me.body());
        assertEquals("\"ada [ADMIN, AUDITOR, CLERK, offline_access]\"", me.body());
    }

    @Test
    void scopesArePermissionsAndClaimsComeFromConfig() {
        dev.blackmarlin.core.config.Config config = dev.blackmarlin.core.config.Config.load(new String[] {
            "--auth.jwt-secret=" + SECRET, "--auth.audience=orders-api",
            "--auth.roles-claim=realm_access.roles, resource_access.orders-api.roles",
            "--auth.permissions-claim=scope"});
        JwtAuthenticator jwt = JwtAuthenticator.builder().fromConfig(config, "auth").build();
        try (TestApp app = TestApp.builder(TokensModule.class).override(Authenticator.class, jwt).start()) {
            var client = app.client().withHeader("Authorization", "Bearer " + keycloakToken());
            assertEquals("\"ada [ADMIN, CLERK, offline_access]\"", client.get("/me").body());
            assertEquals("\"[invoices:read, invoices:write, openid]\"", client.get("/me/permissions").body());
        }
    }

    @Test
    void aClaimPathNeedsAName() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> JwtAuthenticator.builder().rolesClaim(" "));
        assertEquals("rolesClaim needs a claim name, such as \"roles\" or \"realm_access.roles\".", e.getMessage());
    }

    @Test
    void googlesMapOfCertificatesIsAKeySetToo(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        // A self-signed certificate made for this test, as Google publishes Firebase's keys.
        java.nio.file.Path store = dir.resolve("test.p12");
        Process keytool = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "k1", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=test", "-validity", "1",
            "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "test-only", "-keypass", "test-only")
            .redirectErrorStream(true).start();
        assertEquals(0, keytool.waitFor(), new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        java.security.KeyStore keys = java.security.KeyStore.getInstance("PKCS12");
        try (var in = java.nio.file.Files.newInputStream(store)) {
            keys.load(in, "test-only".toCharArray());
        }
        String pem = "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder().encodeToString(
            keys.getCertificate("k1").getEncoded()) + "\n-----END CERTIFICATE-----\n";

        List<Jwks.Jwk> found = Jwks.parse(Json.write(Map.of("k1", pem)));
        assertEquals(1, found.size());
        assertEquals("k1", found.getFirst().kid());
        assertEquals(keys.getCertificate("k1").getPublicKey(), found.getFirst().key());

        IllegalStateException neither = assertThrows(IllegalStateException.class, () -> Jwks.parse("{\"k1\": \"text\"}"));
        assertTrue(neither.getMessage().contains("or a map of key ids to X.509 certificates"), neither.getMessage());
    }
}
