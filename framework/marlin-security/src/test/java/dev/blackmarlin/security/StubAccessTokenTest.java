package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.security.tokens.TokensModule;
import dev.blackmarlin.testing.StubOidcProvider;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** StubOidcProvider.accessToken: tokens an app configured with the stub's issuer accepts. */
class StubAccessTokenTest {

    private static TestResponse call(Authenticator authenticator, String token) {
        try (TestApp app = TestApp.builder(TokensModule.class).override(Authenticator.class, authenticator).start()) {
            return app.client().withHeader("Authorization", "Bearer " + token).get("/me");
        }
    }

    @Test
    void anAccessTokenPassesDiscoveryAndTheAudienceWithItsRoles() {
        try (StubOidcProvider idp = StubOidcProvider.start()) {
            JwtAuthenticator jwt = JwtAuthenticator.builder().issuerUri(idp.issuer()).audience("orders-api")
                .rolesClaim("https://example.com/roles").build();
            String token = idp.accessToken(idp.user("auth0|ada").claim("https://example.com/roles", List.of("ADMIN")),
                "orders-api");
            TestResponse ok = call(jwt, token);
            assertEquals(200, ok.status(), ok.body());
            assertEquals("auth0|ada [ADMIN]", ok.body().replace("\"", ""));
        }
    }

    @Test
    void anotherAudienceOrAPastExpiryIsRefused() {
        try (StubOidcProvider idp = StubOidcProvider.start()) {
            JwtAuthenticator jwt = JwtAuthenticator.builder().issuerUri(idp.issuer()).audience("orders-api").build();
            TestResponse other = call(jwt, idp.accessToken(idp.user("ada"), "billing-api"));
            assertEquals(401, other.status(), other.body());

            long past = Instant.now().minusSeconds(3600).getEpochSecond();
            TestResponse expired = call(jwt, idp.accessToken(idp.user("ada").claim("exp", past), "orders-api"));
            assertEquals(401, expired.status(), expired.body());
            assertTrue(expired.body().contains("expired"), expired.body());
        }
    }
}
