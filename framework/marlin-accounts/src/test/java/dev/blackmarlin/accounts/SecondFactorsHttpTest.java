package dev.blackmarlin.accounts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.accounts.app.SentCodes;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.accounts.app.AccountsTestModule;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Second factors over HTTP: setting them up, signing in with them, and step-up for @SecondFactor routes. */
@MarlinTest(AccountsTestModule.class)
class SecondFactorsHttpTest {

    private static final String PASSWORD = "correct horse battery";

    /** A registered account, signed in with its password alone. */
    private static TestClient account(TestClient client, String email) {
        assertEquals(201, client.post("/auth/register", Map.of("email", email, "password", PASSWORD)).status());
        return bearer(client, client.post("/auth/sign-in", Map.of("email", email, "password", PASSWORD)));
    }

    private static TestClient bearer(TestClient client, TestResponse tokens) {
        assertEquals(200, tokens.status(), tokens.body());
        return client.withHeader("Authorization", "Bearer " + tokens.json(Map.class).get("accessToken"));
    }

    /** Sets up an authenticator app and returns its secret and the recovery codes. */
    private static Map<String, Object> withTotp(TestClient account) {
        Map<?, ?> setup = account.post("/auth/me/mfa/totp", null).json(Map.class);
        assertTrue(((String) setup.get("uri")).startsWith("otpauth://totp/Black%20Marlin%20app:"), setup.toString());
        String secret = (String) setup.get("secret");
        TestResponse wrong = account.post("/auth/me/mfa/totp/confirm", Map.of("code", "12345"));
        assertEquals(400, wrong.status(), wrong.body());
        TestResponse confirmed = account.post("/auth/me/mfa/totp/confirm", Map.of("code", Totp.code(secret, Instant.now())));
        assertEquals(200, confirmed.status(), confirmed.body());
        return Map.of("secret", secret, "recoveryCodes", confirmed.json(Map.class).get("recoveryCodes"));
    }

    private static Map<?, ?> challenge(TestClient client, String email) {
        TestResponse response = client.post("/auth/sign-in", Map.of("email", email, "password", PASSWORD));
        assertEquals(200, response.status(), response.body());
        Map<?, ?> body = response.json(Map.class);
        assertFalse(body.containsKey("accessToken"), body.toString());
        return body;
    }

    private static Map<?, ?> claims(TestResponse tokens) {
        String payload = ((String) tokens.json(Map.class).get("accessToken")).split("\\.")[1];
        return (Map<?, ?>) Json.parse(new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8));
    }

    @Test
    void anAuthenticatorAppIsAskedForAtSignInAndEachCodeWorksOnce(TestClient client, Db db) {
        TestClient ada = account(client, "ada@example.com");
        Map<String, Object> totp = withTotp(ada);
        assertEquals(10, ((List<?>) totp.get("recoveryCodes")).size());
        assertEquals(Map.of("totp", true, "emailCodes", false, "sms", false, "recoveryCodesLeft", 10L),
            withoutNulls(ada.get("/auth/me/mfa").json(Map.class)));

        Map<?, ?> challenge = challenge(client, "ada@example.com");
        assertEquals(List.of("totp", "recovery"), challenge.get("methods"));
        assertEquals(300L, ((Number) challenge.get("expiresIn")).longValue());
        // The confirm used this step; the app's next code signs in.
        String code = Totp.code((String) totp.get("secret"), Instant.now().plusSeconds(30));
        Map<String, Object> answer = Map.of("challenge", challenge.get("challenge"), "method", "totp", "code", code);
        TestResponse signedIn = client.post("/auth/sign-in/second-factor", answer);
        assertEquals(200, signedIn.status(), signedIn.body());
        assertEquals(List.of("pwd", "otp", "mfa"), claims(signedIn).get("amr"));
        assertTrue(claims(signedIn).get("auth_time") instanceof Number);

        TestResponse replayed = client.post("/auth/sign-in/second-factor", answer);
        assertEquals(401, replayed.status(), replayed.body());
        assertTrue(replayed.body().contains("Wrong or expired code"), replayed.body());

        // A refresh keeps how the sign-in happened.
        TestResponse refreshed = client.post("/auth/refresh", Map.of("refreshToken", signedIn.json(Map.class).get("refreshToken")));
        assertEquals(List.of("pwd", "otp", "mfa"), claims(refreshed).get("amr"));
        assertEquals(claims(signedIn).get("auth_time"), claims(refreshed).get("auth_time"));

        // The secret is encrypted in the table, and recovery codes are hashes.
        byte[] stored = db.query("select f.totp_secret from marlin_second_factors f join marlin_accounts a on a.id = f.account_id"
            + " where a.email = 'ada@example.com'", row -> row.getBytes(1)).getFirst();
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains(new String(Totp.fromBase32((String) totp.get("secret")),
            StandardCharsets.ISO_8859_1)));
        String hash = db.query("select r.hash from marlin_recovery_codes r join marlin_accounts a on a.id = r.account_id"
            + " where a.email = 'ada@example.com'", row -> row.getString(1)).getFirst();
        assertTrue(hash.startsWith("sha256:"), hash);
    }

    @Test
    void aRecoveryCodeSignsInOnce(TestClient client) {
        Map<String, Object> totp = withTotp(account(client, "bob@example.com"));
        String recovery = (String) ((List<?>) totp.get("recoveryCodes")).getFirst();
        assertTrue(recovery.matches("[a-z2-9]{5}-[a-z2-9]{5}"), recovery);
        Map<?, ?> challenge = challenge(client, "bob@example.com");
        TestResponse signedIn = client.post("/auth/sign-in/second-factor",
            Map.of("challenge", challenge.get("challenge"), "method", "recovery", "code", recovery.toUpperCase()));
        assertEquals(200, signedIn.status(), signedIn.body());
        TestResponse again = client.post("/auth/sign-in/second-factor",
            Map.of("challenge", challenge(client, "bob@example.com").get("challenge"), "method", "recovery", "code", recovery));
        assertEquals(401, again.status());
        assertEquals(9, ((Number) bearer(client, signedIn).get("/auth/me/mfa").json(Map.class).get("recoveryCodesLeft")).intValue());
    }

    @Test
    void wrongCodesCountWithWrongPasswordsAndTheRightPasswordDoesntResetThem(TestClient client) {
        withTotp(account(client, "cy@example.com"));
        for (int i = 0; i < 5; i++) {
            Map<?, ?> challenge = challenge(client, "cy@example.com");
            TestResponse wrong = client.post("/auth/sign-in/second-factor",
                Map.of("challenge", challenge.get("challenge"), "method", "recovery", "code", "aaaaa-aaaaa"));
            assertEquals(401, wrong.status(), wrong.body());
        }
        TestResponse locked = client.post("/auth/sign-in", Map.of("email", "cy@example.com", "password", PASSWORD));
        assertEquals(429, locked.status(), locked.body());
        assertTrue(locked.body().contains("Too many wrong passwords or codes"), locked.body());
    }

    @Test
    void aChallengeIsNeitherAnAccessTokenNorForgeable(TestClient client) {
        withTotp(account(client, "dee@example.com"));
        String challenge = (String) challenge(client, "dee@example.com").get("challenge");
        assertEquals(401, client.withHeader("Authorization", "Bearer " + challenge).get("/auth/me").status());

        String forged = challenge.substring(0, challenge.indexOf('.')) + ".AAAA";
        TestResponse response = client.post("/auth/sign-in/second-factor", Map.of("challenge", forged, "method", "recovery",
            "code", "aaaaa-aaaaa"));
        assertEquals(401, response.status());
        assertTrue(response.body().contains("This sign-in expired or isn't valid"), response.body());
        // A token sign-in's challenge doesn't start a session.
        TestResponse session = client.post("/auth/session/second-factor", Map.of("challenge", challenge, "method", "recovery",
            "code", "aaaaa-aaaaa"));
        assertEquals(401, session.status());
    }

    @Test
    void codesByEmailAreSentForTheChallenge(TestClient client, SentCodes sent) {
        TestClient eve = account(client, "eve@example.com");
        TestResponse enabled = eve.post("/auth/me/mfa/email", null);
        assertEquals(10, ((List<?>) enabled.json(Map.class).get("recoveryCodes")).size());

        Map<?, ?> challenge = challenge(client, "eve@example.com");
        assertEquals(List.of("email", "recovery"), challenge.get("methods"));
        TestResponse send = client.post("/auth/sign-in/send-code", Map.of("challenge", challenge.get("challenge"), "method", "email"));
        assertEquals(200, send.status(), send.body());
        assertEquals("eve@example.com", sent.last().to());
        TestResponse tooSoon = client.post("/auth/sign-in/send-code", Map.of("challenge", challenge.get("challenge"), "method", "email"));
        assertEquals(429, tooSoon.status(), tooSoon.body());

        TestResponse signedIn = client.post("/auth/sign-in/second-factor",
            Map.of("challenge", challenge.get("challenge"), "method", "email", "code", sent.last().code()));
        assertEquals(200, signedIn.status(), signedIn.body());
    }

    @Test
    void aPhoneIsVerifiedBeforeSmsCodesAndShownMasked(TestClient client, SentCodes sent) {
        TestClient fay = account(client, "fay@example.com");
        TestResponse bad = fay.post("/auth/me/mfa/sms", Map.of("phone", "07700 900123"));
        assertEquals(400, bad.status(), bad.body());
        assertTrue(bad.body().contains("international format"), bad.body());

        assertEquals(200, fay.post("/auth/me/mfa/sms", Map.of("phone", "+44 7700 900123")).status());
        assertEquals("+447700900123", sent.last().to());
        TestResponse confirmed = fay.post("/auth/me/mfa/sms/confirm", Map.of("phone", "+447700900123", "code", sent.last().code()));
        assertEquals(200, confirmed.status(), confirmed.body());
        Map<?, ?> status = fay.get("/auth/me/mfa").json(Map.class);
        assertEquals(true, status.get("sms"));
        assertEquals("+44******23", status.get("phone"));
        assertEquals(List.of("sms", "recovery"), challenge(client, "fay@example.com").get("methods"));
    }

    @Test
    void secondFactorRoutesAskForARecentOneAndStepUpGivesIt(TestClient client) {
        TestClient gus = account(client, "gus@example.com");
        Map<String, Object> totp = withTotp(gus);
        // The password-only token predates the second factor.
        TestResponse refused = gus.delete("/auth/me/mfa/totp");
        assertEquals(401, refused.status(), refused.body());
        assertEquals("Bearer error=\"insufficient_user_authentication\", error_description=\"A second factor is required\","
            + " max_age=600", refused.header("WWW-Authenticate").orElse(""));

        String recovery = (String) ((List<?>) totp.get("recoveryCodes")).get(1);
        TestResponse steppedUp = gus.post("/auth/step-up", Map.of("method", "recovery", "code", recovery));
        assertEquals(200, steppedUp.status(), steppedUp.body());
        assertEquals(204, bearer(client, steppedUp).delete("/auth/me/mfa/totp").status());
        // With no factor left, sign-in is the password alone again.
        assertTrue(client.post("/auth/sign-in", Map.of("email", "gus@example.com", "password", PASSWORD)).json(Map.class)
            .containsKey("accessToken"));
    }

    @Test
    void browsersFinishSignInWithASessionThatCarriesTheSecondFactor(TestClient client) {
        Map<String, Object> totp = withTotp(account(client, "hal@example.com"));
        TestResponse started = client.post("/auth/session", Map.of("email", "hal@example.com", "password", PASSWORD));
        assertTrue(started.header("Set-Cookie").isEmpty(), "no session before the second factor");
        String challenge = (String) started.json(Map.class).get("challenge");
        TestResponse session = client.post("/auth/session/second-factor",
            Map.of("challenge", challenge, "method", "recovery", "code", ((List<?>) totp.get("recoveryCodes")).getFirst()));
        assertEquals(200, session.status(), session.body());
        TestClient browser = client.withHeader("Cookie", session.header("Set-Cookie").orElseThrow().split(";")[0])
            .withHeader("X-CSRF-Token", (String) session.json(Map.class).get("csrfToken"));
        // A @SecondFactor(within = "PT10M") route: the session's sign-in had one just now.
        TestResponse codes = browser.post("/auth/me/mfa/recovery-codes", null);
        assertEquals(200, codes.status(), codes.body());
    }

    private static Map<?, ?> withoutNulls(Map<?, ?> map) {
        Map<Object, Object> out = new java.util.HashMap<>(map);
        out.values().removeIf(java.util.Objects::isNull);
        return out;
    }
}
