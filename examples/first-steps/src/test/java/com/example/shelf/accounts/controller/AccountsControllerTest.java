package com.example.shelf.accounts.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class AccountsControllerTest {

    @Test
    void registersSignsInAndRefreshes(TestClient client) {
        var registered = client.post("/auth/register", Map.of("email", "ada@example.com", "password", "correct horse battery"));
        assertEquals(201, registered.status(), registered.body());

        var signedIn = client.post("/auth/sign-in", Map.of("email", "ada@example.com", "password", "correct horse battery"));
        assertEquals(200, signedIn.status(), signedIn.body());
        assertEquals("10", signedIn.header("RateLimit-Limit").orElseThrow(), "sign-in is rate limited per address");
        var tokens = signedIn.json(Map.class);
        var me = client.withHeader("Authorization", "Bearer " + tokens.get("accessToken")).get("/auth/me");
        assertEquals("ada@example.com", me.json(Map.class).get("email"));

        assertEquals(200, client.post("/auth/refresh", Map.of("refreshToken", tokens.get("refreshToken"))).status());
        // The replaced refresh token no longer works.
        assertEquals(401, client.post("/auth/refresh", Map.of("refreshToken", tokens.get("refreshToken"))).status());
    }

    @Test
    void browsersUseASessionCookieAndTheCsrfToken(TestClient client) {
        client.post("/auth/register", Map.of("email", "cy@example.com", "password", "correct horse battery"));
        var started = client.post("/auth/session", Map.of("email", "cy@example.com", "password", "correct horse battery"));
        assertEquals(200, started.status(), started.body());
        var browser = client.withHeader("Cookie", started.header("Set-Cookie").orElseThrow().split(";")[0]);
        assertEquals("cy@example.com", browser.get("/auth/me").json(Map.class).get("email"));

        // Changes need the CSRF token, which pages on other sites can't read.
        assertEquals(403, browser.delete("/auth/session").status());
        var csrf = (String) started.json(Map.class).get("csrfToken");
        assertEquals(204, browser.withHeader("X-CSRF-Token", csrf).delete("/auth/session").status());
        assertEquals(401, browser.get("/auth/me").status());
    }

    @Test
    void aWrongPasswordIs401(TestClient client) {
        client.post("/auth/register", Map.of("email", "bob@example.com", "password", "correct horse battery"));
        assertEquals(401, client.post("/auth/sign-in", Map.of("email", "bob@example.com", "password", "wrong password")).status());
    }
}
