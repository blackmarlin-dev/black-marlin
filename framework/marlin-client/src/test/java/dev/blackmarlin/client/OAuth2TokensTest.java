package dev.blackmarlin.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.testing.StubServer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The client credentials grant: tokens fetched, cached, refreshed, and sent by configured clients. */
class OAuth2TokensTest {

    private final StubServer stub = StubServer.start();

    @AfterEach
    void stop() {
        stub.close();
    }

    private static Config config(Map<String, String> properties) {
        String[] args = properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        return Config.load(Path.of("build", "no-config"), args, Map.of(), OAuth2TokensTest.class.getClassLoader());
    }

    private static Map<String, String> form(StubServer.Request request) {
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        for (String pair : request.text().split("&")) {
            String[] kv = pair.split("=", 2);
            fields.put(java.net.URLDecoder.decode(kv[0], StandardCharsets.UTF_8), java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    @Test
    void aConfiguredClientSendsACachedTokenFromTheClientCredentialsGrant() {
        stub.on("POST", "/oauth/token").reply(200, Map.of("access_token", "t-1", "token_type", "Bearer", "expires_in", 3600));
        stub.on("GET", "/invoices").reply(200, Map.of("count", 2));
        Config config = config(Map.of("marlin.clients.billing.url", stub.url(),
            "marlin.clients.billing.oauth2.token-uri", stub.url() + "/oauth/token",
            "marlin.clients.billing.oauth2.client-id", "orders api",
            "marlin.clients.billing.oauth2.client-secret", "s3cret:x",
            "marlin.clients.billing.oauth2.scope", "invoices:read invoices:write"));
        try (Http http = Http.builder().fromConfig(config, "billing").build()) {
            http.get("/invoices").send();
            http.get("/invoices").send();
        }
        var token = stub.requests().stream().filter(r -> r.path().equals("/oauth/token")).toList();
        assertEquals(1, token.size(), "one fetch, then the cached token");
        assertEquals("Basic " + Base64.getEncoder().encodeToString("orders+api:s3cret%3Ax".getBytes(StandardCharsets.UTF_8)),
            token.getFirst().header("Authorization").orElseThrow());
        assertEquals(Map.of("grant_type", "client_credentials", "scope", "invoices:read invoices:write"), form(token.getFirst()));
        assertEquals("Bearer t-1", stub.lastRequest().header("Authorization").orElseThrow());
    }

    @Test
    void tokensAreFetchedAgainBeforeTheyExpireAndAfterA401() {
        stub.on("POST", "/token").reply(200, Map.of("access_token", "t-1", "expires_in", 300))
            .reply(200, Map.of("access_token", "t-2", "expires_in", 300))
            .reply(200, Map.of("access_token", "t-3", "expires_in", 300));
        MovingClock clock = new MovingClock();
        OAuth2Tokens tokens = OAuth2Tokens.builder().tokenUri(stub.url() + "/token").clientId("orders").clientSecret("s")
            .authMethod(OAuth2Tokens.AuthMethod.CLIENT_SECRET_POST).clock(clock).build();
        assertEquals("t-1", tokens.token());
        clock.now = clock.now.plusSeconds(239);
        assertEquals("t-1", tokens.token());
        clock.now = clock.now.plusSeconds(1);
        assertEquals("t-2", tokens.token(), "a minute before it expires");
        assertEquals("orders", form(stub.lastRequest()).get("client_id"));
        assertEquals("s", form(stub.lastRequest()).get("client_secret"));

        stub.on("GET", "/api").reply(401).reply(200, Map.of());
        try (Http http = Http.builder().baseUrl(stub.url()).intercept(tokens.interceptor()).build()) {
            assertEquals(200, http.get("/api").send().status());
        }
        assertEquals("Bearer t-3", stub.lastRequest().header("Authorization").orElseThrow());
    }

    @Test
    void privateKeyJwtSignsAnAssertionForTheTokenEndpoint() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        stub.on("POST", "/token").reply(200, Map.of("access_token", "t", "expires_in", 600));
        OAuth2Tokens tokens = OAuth2Tokens.builder().tokenUri(stub.url() + "/token").clientId("orders")
            .privateKey(pair.getPrivate()).build();
        tokens.token();
        Map<String, String> sent = form(stub.lastRequest());
        assertEquals("urn:ietf:params:oauth:client-assertion-type:jwt-bearer", sent.get("client_assertion_type"));
        String[] jwt = sent.get("client_assertion").split("\\.");
        Map<?, ?> claims = (Map<?, ?>) Json.parse(new String(Base64.getUrlDecoder().decode(jwt[1]), StandardCharsets.UTF_8));
        assertEquals("orders", claims.get("iss"));
        assertEquals(stub.url() + "/token", claims.get("aud"));
        Signature verify = Signature.getInstance("SHA256withRSA");
        verify.initVerify((RSAPublicKey) pair.getPublic());
        verify.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(verify.verify(Base64.getUrlDecoder().decode(jwt[2])));
    }

    @Test
    void theTokenEndpointIsDiscoveredFromTheIssuerOnFirstUse() {
        stub.on("GET", "/realms/acme/.well-known/openid-configuration")
            .reply(200, Map.of("issuer", stub.url() + "/realms/acme", "token_endpoint", stub.url() + "/realms/acme/token"));
        stub.on("POST", "/realms/acme/token").reply(200, Map.of("access_token", "t", "expires_in", 600));
        OAuth2Tokens tokens = OAuth2Tokens.builder().issuerUri(stub.url() + "/realms/acme/").clientId("orders").clientSecret("s").build();
        assertEquals(0, stub.requests().size(), "nothing is fetched at startup");
        assertEquals("t", tokens.token());
    }

    @Test
    void refusalsAndMissingSettingsNameTheFix() {
        stub.on("POST", "/token").reply(401, Map.of("error", "invalid_client"));
        OAuth2Tokens tokens = OAuth2Tokens.builder().name("billing").tokenUri(stub.url() + "/token").clientId("orders")
            .clientSecret("wrong").build();
        HttpCallException refused = assertThrows(HttpCallException.class, tokens::token);
        assertTrue(refused.getMessage().contains("invalid_client"), refused.getMessage());
        assertTrue(refused.getMessage().contains("marlin.clients.billing.oauth2"), refused.getMessage());

        ConfigException noEndpoint = assertThrows(ConfigException.class, () -> Http.builder().fromConfig(config(Map.of(
            "marlin.clients.billing.url", stub.url(), "marlin.clients.billing.oauth2.client-id", "orders",
            "marlin.clients.billing.oauth2.client-secret", "s")), "billing"));
        assertTrue(noEndpoint.getMessage().contains("Set marlin.clients.billing.oauth2.token-uri"), noEndpoint.getMessage());
        ConfigException both = assertThrows(ConfigException.class, () -> Http.builder().fromConfig(config(Map.of(
            "marlin.clients.billing.url", stub.url(), "marlin.clients.billing.token", "fixed",
            "marlin.clients.billing.oauth2.token-uri", stub.url() + "/token",
            "marlin.clients.billing.oauth2.client-id", "orders", "marlin.clients.billing.oauth2.client-secret", "s")), "billing"));
        assertTrue(both.getMessage().contains("Keep one"), both.getMessage());
    }

    private static final class MovingClock extends Clock {
        Instant now = Instant.parse("2026-01-01T09:00:00Z");

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
