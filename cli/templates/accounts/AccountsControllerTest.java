package {{basePkg}}.accounts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.accounts.Totp;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.time.Instant;
import java.util.List;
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

    @Test
    void anAuthenticatorAppBecomesASecondFactor(TestClient client) {
        var password = Map.of("email", "dee@example.com", "password", "correct horse battery");
        client.post("/auth/register", password);
        var dee = client.withHeader("Authorization", "Bearer " + client.post("/auth/sign-in", password).json(Map.class).get("accessToken"));
        var setup = dee.post("/auth/me/mfa/totp", null).json(Map.class);
        var confirmed = dee.post("/auth/me/mfa/totp/confirm", Map.of("code", Totp.code((String) setup.get("secret"), Instant.now())));
        assertEquals(200, confirmed.status(), confirmed.body());
        var recoveryCodes = (List<?>) confirmed.json(Map.class).get("recoveryCodes");
        assertEquals(10, recoveryCodes.size());

        // Now the password alone gets a challenge, not tokens.
        var challenge = client.post("/auth/sign-in", password).json(Map.class);
        assertEquals(List.of("totp", "recovery"), challenge.get("methods"));
        var signedIn = client.post("/auth/sign-in/second-factor",
            Map.of("challenge", challenge.get("challenge"), "method", "recovery", "code", recoveryCodes.getFirst()));
        assertEquals(200, signedIn.status(), signedIn.body());

        // Turning it off needs a recent second factor: the first token had none.
        assertEquals(401, dee.delete("/auth/me/mfa/totp").status());
        var withSecondFactor = client.withHeader("Authorization", "Bearer " + signedIn.json(Map.class).get("accessToken"));
        assertEquals(204, withSecondFactor.delete("/auth/me/mfa/totp").status());
    }
}
