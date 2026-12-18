package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.security.sessions.MovableClock;
import dev.blackmarlin.security.sessions.SessionsModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Cookie sessions over HTTP: the cookie, CSRF tokens, expiry and sign-out. */
@MarlinTest(SessionsModule.class)
class SessionsTest {

    /** A signed-in browser: its cookie, and the CSRF token its JavaScript keeps. */
    record Browser(String cookie, String csrf) {
    }

    private static Browser signIn(TestClient client, String user) {
        TestResponse response = client.post("/session", Map.of("user", user));
        assertEquals(200, response.status(), response.body());
        String setCookie = response.header("Set-Cookie").orElseThrow();
        assertTrue(setCookie.startsWith("__Host-session=") && setCookie.contains("; Secure; HttpOnly; SameSite=Lax"), setCookie);
        assertTrue(!setCookie.contains("Max-Age"), "a browser-session cookie: " + setCookie);
        String cookie = setCookie.substring(0, setCookie.indexOf(';'));
        return new Browser(cookie, (String) response.json(Map.class).get("csrfToken"));
    }

    @Test
    void theCookieSignsInReads(TestClient client) {
        Browser ada = signIn(client, "ada");
        TestResponse me = client.withHeader("Cookie", ada.cookie()).get("/me");
        assertEquals(200, me.status(), me.body());
        assertEquals("ada [EDITOR]", me.json());
        assertEquals(401, client.withHeader("Cookie", "__Host-session=made-up").get("/me").status());
    }

    @Test
    void changesNeedTheCsrfToken(TestClient client) {
        Browser ada = signIn(client, "ada");
        TestClient browser = client.withHeader("Cookie", ada.cookie());
        TestResponse forged = browser.post("/notes", Map.of());
        assertEquals(403, forged.status());
        assertTrue(forged.body().contains("Missing X-CSRF-Token header"), forged.body());
        TestResponse wrong = browser.withHeader("X-CSRF-Token", "guess").post("/notes", Map.of());
        assertTrue(wrong.body().contains("Wrong X-CSRF-Token header"), wrong.body());
        TestResponse saved = browser.withHeader("X-CSRF-Token", ada.csrf()).post("/notes", Map.of());
        assertEquals(201, saved.status(), saved.body());
        assertEquals("saved by ada", saved.json());
    }

    @Test
    void htmlFormsSendTheTokenInAHiddenField(TestClient client) {
        Browser ada = signIn(client, "ada");
        TestClient form = client.withHeader("Cookie", ada.cookie()).withHeader("Content-Type", "application/x-www-form-urlencoded");

        TestResponse saved = form.post("/notes/form", "text=hello+world&_csrf=" + ada.csrf());
        TestResponse forged = form.post("/notes/form", "text=hello");
        TestResponse wrong = form.post("/notes/form", "text=hello&_csrf=guess");

        assertEquals(201, saved.status(), saved.body());
        assertEquals("hello world by ada", saved.json(), "the route still reads the form");
        assertEquals(403, forged.status());
        assertTrue(forged.body().contains("Missing X-CSRF-Token header (or _csrf form field)"), forged.body());
        assertEquals(403, wrong.status());
    }

    @Test
    void viewsGetTheSessionsCsrfToken(TestClient client) {
        Browser ada = signIn(client, "ada");
        assertEquals(Map.of("csrfToken", ada.csrf()), client.withHeader("Cookie", ada.cookie()).get("/view-globals").json());
        assertEquals(Map.of(), client.get("/view-globals").json(), "no session, no token");
    }

    @Test
    void signingInAgainReplacesTheSession(TestClient client) {
        Browser first = signIn(client, "ada");
        TestResponse again = client.withHeader("Cookie", first.cookie()).post("/session", Map.of("user", "ada"));
        String second = again.header("Set-Cookie").orElseThrow().split(";")[0];
        assertNotEquals(first.cookie(), second);
        assertEquals(401, client.withHeader("Cookie", first.cookie()).get("/me").status(), "the old cookie stops working");
        assertEquals(200, client.withHeader("Cookie", second).get("/me").status());
    }

    @Test
    void signingOutEndsTheSessionAndDeletesTheCookie(TestClient client) {
        Browser ada = signIn(client, "ada");
        TestClient browser = client.withHeader("Cookie", ada.cookie());
        assertEquals(403, browser.delete("/session").status(), "sign-out needs the token too");
        TestResponse out = browser.withHeader("X-CSRF-Token", ada.csrf()).delete("/session");
        assertEquals(204, out.status());
        assertTrue(out.header("Set-Cookie").orElseThrow().startsWith("__Host-session=; Path=/; Max-Age=0"));
        assertEquals(401, browser.get("/me").status());
    }

    @Test
    void idleSessionsExpireAndActiveOnesHitTheAbsoluteLimit(TestClient client, MovableClock clock) {
        Browser idle = signIn(client, "ada");
        clock.advance(Duration.ofMinutes(31));
        assertEquals(401, client.withHeader("Cookie", idle.cookie()).get("/me").status());

        Browser active = signIn(client, "bob");
        for (int i = 0; i < 5; i++) {          // a request every 20 minutes keeps it alive...
            clock.advance(Duration.ofMinutes(20));
            assertEquals(200, client.withHeader("Cookie", active.cookie()).get("/me").status(), "after " + (i + 1) * 20 + " min");
        }
        clock.advance(Duration.ofMinutes(20));  // ...until two hours after sign-in
        assertEquals(401, client.withHeader("Cookie", active.cookie()).get("/me").status());
    }

    @Test
    void endingEverySessionOfAUser(TestClient client, Sessions sessions) {
        Browser laptop = signIn(client, "grace");          // the app, and its store, is shared by the class's tests
        Browser phone = signIn(client, "grace");
        Browser other = signIn(client, "hal");
        assertEquals(2, sessions.endAllFor("grace"));
        assertEquals(401, client.withHeader("Cookie", laptop.cookie()).get("/me").status());
        assertEquals(401, client.withHeader("Cookie", phone.cookie()).get("/me").status());
        assertEquals(200, client.withHeader("Cookie", other.cookie()).get("/me").status());
    }

    @Test
    void anAuthorizationHeaderWinsOverTheCookie(TestClient client) {
        Browser ada = signIn(client, "ada");
        TestResponse response = client.withHeader("Cookie", ada.cookie()).withHeader("Authorization", "Bearer nope").get("/me");
        assertEquals(401, response.status(), "the cookie isn't used when another credential is sent");
    }

    @Test
    void refusesUnsafeSettings() {
        InMemorySessionStore store = new InMemorySessionStore();
        assertThrows(IllegalStateException.class,
            () -> Sessions.builder(store).idleTimeout(Duration.ofHours(2)).absoluteTimeout(Duration.ofHours(1)).build());
        IllegalArgumentException none = assertThrows(IllegalArgumentException.class,
            () -> Sessions.builder(store).secure(false).sameSite(dev.blackmarlin.core.http.Cookie.SameSite.NONE).build());
        assertTrue(none.getMessage().contains("SameSite=None without Secure"), none.getMessage());
        assertEquals("session", Sessions.builder(store).secure(false).build().cookieName());
    }
}
