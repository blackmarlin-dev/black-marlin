package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.security.app.OrdersModule;
import dev.blackmarlin.testing.AccessContract;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import dev.blackmarlin.testing.WithUser;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Deny by default at runtime: the generated access checks, JwtAuthenticator and test users. */
@MarlinTest(OrdersModule.class)
class AccessTest {

    private static String token(Map<String, Object> overrides) {
        Map<String, Object> claims = new HashMap<>(Map.of("sub", "ada", "iss", "https://id.test", "aud", "orders-api",
            "exp", Instant.now().plusSeconds(600).getEpochSecond()));
        claims.putAll(overrides);
        claims.values().removeIf(v -> v.equals(""));
        return Jwt.sign(claims, OrdersModule.SECRET);
    }

    private static TestClient bearer(TestClient client, Map<String, Object> claims) {
        return client.withHeader("Authorization", "Bearer " + token(claims));
    }

    @TestFactory
    Stream<DynamicTest> everyProtectedRouteRefusesStrangers(TestApp app) {
        return AccessContract.verify(app);
    }

    @Test
    void theContractCoversEveryProtectedRoute(TestApp app) {
        List<String> names = AccessContract.verify(app).map(DynamicTest::getDisplayName).toList();
        assertEquals(List.of(
            "GET /orders/{id} answers 401 without credentials",
            "DELETE /orders/{id} answers 401 without credentials",
            "DELETE /orders/{id} answers 403 without roles ADMIN or SUPPORT",
            "POST /orders/{id}/refund answers 401 without credentials",
            "POST /orders/{id}/refund answers 403 without permissions orders:read and orders:refund",
            "POST /orders/{id}/audit answers 401 without credentials",
            "POST /orders/{id}/audit answers 403 without roles ADMIN and AUDITOR, and permission orders:read",
            "GET /orders/{id}/invoice answers 401 without credentials",
            "POST /orders/{id}/cancel answers 401 without credentials",
            "POST /orders/{id}/cancel answers 403 without permission orders:cancel",
            "POST /orders/{id}/payout answers 401 without credentials",
            "POST /orders/{id}/payout answers 403 without permission orders:refund",
            "POST /orders/{id}/payout answers 401 without a second factor in the last 10 minutes"), names);
    }

    @Test
    void aSecondFactorRouteAsksForARecentOneWithAnRfc9470Challenge(TestClient client) {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> permitted = Map.of("scope", "orders:refund");
        TestResponse password = bearer(client, Map.of("scope", "orders:refund", "amr", List.of("pwd"), "auth_time", now))
            .post("/orders/7/payout", null);
        assertEquals(401, password.status(), password.body());
        assertEquals("Bearer error=\"insufficient_user_authentication\", error_description=\"A second factor is required\","
            + " max_age=600", password.header("WWW-Authenticate").orElse(""));
        assertTrue(password.body().contains("This route needs a second factor in the last 10 minutes."), password.body());
        assertEquals(401, bearer(client, permitted).post("/orders/7/payout", null).status());

        assertEquals(204, bearer(client, Map.of("scope", "orders:refund", "amr", List.of("pwd", "mfa"), "auth_time", now))
            .post("/orders/7/payout", null).status());
        assertEquals(401, bearer(client, Map.of("scope", "orders:refund", "amr", List.of("pwd", "mfa"), "auth_time", now - 1200))
            .post("/orders/7/payout", null).status());
        // Without the permission, no second factor helps: 403 first.
        assertEquals(403, bearer(client, Map.of("amr", List.of("pwd", "mfa"), "auth_time", now)).post("/orders/7/payout", null)
            .status());

        TestUser ada = TestUser.of("ada").permissions("orders:refund");
        assertEquals(204, client.as(ada.secondFactor()).post("/orders/7/payout", null).status());
        assertEquals(401, client.as(ada.secondFactorAt(Instant.now().minusSeconds(3600))).post("/orders/7/payout", null).status());
    }

    @Test
    void publicRoutesNeedNobody(TestClient client) {
        assertEquals(200, client.get("/orders").status());
    }

    @Test
    void protectedRoutesAnswer401WithAChallengeAndHowToSignIn(TestClient client) {
        TestResponse response = client.get("/orders/7");
        assertEquals(401, response.status());
        assertEquals("Bearer", response.header("WWW-Authenticate").orElse(""));
        assertTrue(response.body().contains("send an Authorization: Bearer <token> header"), response.body());
    }

    @Test
    void aValidTokenSignsTheCallerIn(TestClient client) {
        TestResponse response = bearer(client, Map.of()).get("/orders/7");
        assertEquals(200, response.status(), response.body());
        assertEquals("{\"caller\":\"ada\",\"id\":\"7\"}", response.body().replace("{\"id\":\"7\",\"caller\":\"ada\"}",
            "{\"caller\":\"ada\",\"id\":\"7\"}"));
    }

    @Test
    void badTokensAreRejectedWithTheReason(TestClient client) {
        long past = Instant.now().minusSeconds(600).getEpochSecond();
        long future = Instant.now().plusSeconds(600).getEpochSecond();
        Map<Map<String, Object>, String> cases = Map.of(
            Map.of("exp", past), "the token expired",
            Map.of("exp", ""), "the token has no exp claim",
            Map.of("nbf", future), "isn't valid yet",
            Map.of("aud", "billing-api"), "aud doesn't include orders-api",
            Map.of("iss", "https://evil.test"), "issuer isn't accepted",
            Map.of("sub", ""), "no sub claim");
        cases.forEach((claims, reason) -> {
            TestResponse response = bearer(client, claims).get("/orders/7");
            assertEquals(401, response.status(), claims.toString());
            assertTrue(response.body().contains(reason), claims + " -> " + response.body());
        });
        String forged = Jwt.sign(Map.of("sub", "ada", "exp", future), "another-secret-0123456789-abcdefghijkl");
        assertEquals(401, client.withHeader("Authorization", "Bearer " + forged).get("/orders/7").status());
        assertEquals(401, client.withHeader("Authorization", "Bearer not.a.jwt").get("/orders/7").status());
    }

    @Test
    void audienceMayBeAList(TestClient client) {
        assertEquals(200, bearer(client, Map.of("aud", List.of("billing-api", "orders-api"))).get("/orders/7").status());
    }

    @Test
    void rolesMatchAnyByDefault(TestClient client) {
        assertEquals(204, bearer(client, Map.of("roles", List.of("SUPPORT"))).delete("/orders/7").status());
        TestResponse denied = bearer(client, Map.of("roles", List.of("USER"))).delete("/orders/7");
        assertEquals(403, denied.status());
        assertTrue(denied.body().contains("This route needs roles ADMIN or SUPPORT."), denied.body());
    }

    @Test
    void matchAllNeedsEveryPermissionFromAScopeString(TestClient client) {
        assertEquals(204, bearer(client, Map.of("scope", "orders:read orders:refund")).post("/orders/7/refund", null).status());
        TestResponse denied = bearer(client, Map.of("scope", "orders:read")).post("/orders/7/refund", null);
        assertEquals(403, denied.status());
        assertTrue(denied.body().contains("permissions orders:read and orders:refund"), denied.body());
    }

    @Test
    void rolesAndPermissionsOnOneRouteAreBothNeeded(TestClient client) {
        TestUser auditor = TestUser.of("ada").roles("ADMIN", "AUDITOR");
        assertEquals(403, client.as(auditor).post("/orders/7/audit", null).status());
        assertEquals(204, client.as(auditor.permissions("orders:read")).post("/orders/7/audit", null).status());
        assertEquals(403, client.as(TestUser.of("ada").roles("ADMIN").permissions("orders:read")).post("/orders/7/audit", null).status());
    }

    @Test
    void aRuleReadsTheRouteParameter(TestClient client) {
        assertEquals(200, client.as(TestUser.of("ada")).get("/orders/7/invoice").status());
        TestResponse denied = client.as(TestUser.of("bob")).get("/orders/7/invoice");
        assertEquals(403, denied.status());
        assertTrue(denied.body().contains("This route needs permission orders:read-any or rule OwnsOrder."), denied.body());
        // With match = ANY, the permission stands in for the rule.
        assertEquals(200, client.as(TestUser.of("bob").permissions("orders:read-any")).get("/orders/7/invoice").status());
        assertEquals(401, client.get("/orders/7/invoice").status());
    }

    @Test
    void withMatchAllTheCallerNeedsThePermissionAndTheRule(TestClient client) {
        TestResponse noPermission = client.as(TestUser.of("ada")).post("/orders/7/cancel", null);
        assertEquals(403, noPermission.status());
        assertTrue(noPermission.body().contains("This route needs permission orders:cancel."), noPermission.body());
        TestResponse notOwner = client.as(TestUser.of("bob").permissions("orders:cancel")).post("/orders/7/cancel", null);
        assertEquals(403, notOwner.status());
        assertTrue(notOwner.body().contains("This route needs rule OwnsOrder."), notOwner.body());
        assertEquals(204, client.as(TestUser.of("ada").permissions("orders:cancel")).post("/orders/7/cancel", null).status());
    }

    @Test
    void testUsersWorkOnlyFromTheAppsOwnClient(TestClient client) {
        assertEquals(200, client.as(TestUser.of("bob")).get("/orders/7").status());
        assertTrue(client.as(TestUser.of("bob")).get("/orders/7").body().contains("\"caller\":\"bob\""));
        assertEquals(401, client.withHeader("X-Marlin-Test-User", "guess.eyJzdWIiOiJib2IifQ").get("/orders/7").status());
        assertEquals(401, client.as(TestUser.of("bob")).anonymous().get("/orders/7").status());
    }

    @Nested
    @WithUser(subject = "carol", roles = "ADMIN")
    class WithAUserForTheWholeClass {

        @Test
        void theClientIsSignedIn(TestClient client) {
            assertEquals(204, client.delete("/orders/7").status());
            assertTrue(client.get("/orders/7").body().contains("\"caller\":\"carol\""));
        }

        @Test
        @WithUser(subject = "dave")
        void aMethodsOwnUserWins(TestClient client) {
            assertEquals(403, client.delete("/orders/7").status());
        }
    }

    @Test
    void anAppWithProtectedRoutesButNoAuthenticatorDoesntStart() {
        var app = Marlin.create(dev.blackmarlin.security.app.NoAuthModule.class, "--marlin.server.port=0",
            "--marlin.server.host=127.0.0.1");
        IllegalStateException e = assertThrows(IllegalStateException.class, app::listen);
        assertTrue(e.getMessage().contains("NoAuthController#secret needs a signed-in caller, but no Authenticator is provided"),
            e.getMessage());
        assertTrue(e.getMessage().contains("`marlin add security`"), e.getMessage());
    }

    @Test
    void aTestAppAlwaysStartsBecauseTestUsersCanSignIn() {
        try (TestApp app = TestApp.start(dev.blackmarlin.security.app.NoAuthModule.class)) {
            assertEquals(401, app.client().get("/secret").status());
            assertEquals(200, app.client().as(TestUser.of("ada")).get("/secret").status());
        }
    }
}
