package dev.blackmarlin.accounts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.accounts.app.AccountsTestModule;
import dev.blackmarlin.accounts.app.RecordedAudit;
import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Accounts and issued API keys over HTTP, on the database stores. */
@MarlinTest(AccountsTestModule.class)
class AccountsHttpTest {

    @Test
    void registerSignInAndCallAProtectedRoute(TestClient client) {
        TestResponse registered = client.post("/auth/register", Map.of("email", "Ada@Example.com", "password", "correct horse battery"));
        assertEquals(201, registered.status(), registered.body());
        assertEquals("ada@example.com", registered.json(Map.class).get("email"));
        assertTrue(!registered.body().contains("argon2"), registered.body());

        Map<?, ?> tokens = signIn(client, "ada@example.com", "correct horse battery");
        TestResponse me = client.withHeader("Authorization", "Bearer " + tokens.get("accessToken")).get("/auth/me");
        assertEquals(200, me.status(), me.body());
        assertEquals("ada@example.com", me.json(Map.class).get("email"));
        assertEquals(401, client.get("/auth/me").status());
    }

    @Test
    void refreshRotatesAndReuseSignsTheThiefOut(TestClient client) {
        client.post("/auth/register", Map.of("email", "bob@example.com", "password", "correct horse battery"));
        Map<?, ?> first = signIn(client, "bob@example.com", "correct horse battery");
        TestResponse second = client.post("/auth/refresh", Map.of("refreshToken", first.get("refreshToken")));
        assertEquals(200, second.status(), second.body());

        TestResponse reused = client.post("/auth/refresh", Map.of("refreshToken", first.get("refreshToken")));
        assertEquals(401, reused.status());
        assertTrue(reused.body().contains("already used"), reused.body());
        TestResponse revoked = client.post("/auth/refresh", Map.of("refreshToken", second.json(Map.class).get("refreshToken")));
        assertEquals(401, revoked.status());
    }

    @Test
    void wrongPasswordsAnswer401ThenLock(TestClient client) {
        client.post("/auth/register", Map.of("email", "cy@example.com", "password", "correct horse battery"));
        for (int i = 0; i < 5; i++) {
            TestResponse wrong = client.post("/auth/sign-in", Map.of("email", "cy@example.com", "password", "nope-nope"));
            assertEquals(401, wrong.status());
            assertTrue(wrong.body().contains("Wrong email or password."), wrong.body());
        }
        TestResponse locked = client.post("/auth/sign-in", Map.of("email", "cy@example.com", "password", "correct horse battery"));
        assertEquals(429, locked.status(), locked.body());
    }

    @Test
    void invalidRequestsGetFieldErrors(TestClient client) {
        TestResponse bad = client.post("/auth/register", Map.of("email", "nope", "password", "short"));
        assertEquals(400, bad.status());
        assertTrue(bad.body().contains("email") && bad.body().contains("password"), bad.body());
        client.post("/auth/register", Map.of("email", "dee@example.com", "password", "correct horse battery"));
        assertEquals(409, client.post("/auth/register", Map.of("email", "DEE@example.com", "password", "another one 123")).status());
    }

    @Test
    void signOutAndPasswordChangeEndSessions(TestClient client) {
        client.post("/auth/register", Map.of("email", "eve@example.com", "password", "correct horse battery"));
        Map<?, ?> laptop = signIn(client, "eve@example.com", "correct horse battery");
        assertEquals(204, client.post("/auth/sign-out", Map.of("refreshToken", laptop.get("refreshToken"))).status());
        assertEquals(401, client.post("/auth/refresh", Map.of("refreshToken", laptop.get("refreshToken"))).status());

        Map<?, ?> phone = signIn(client, "eve@example.com", "correct horse battery");
        TestClient signedIn = client.withHeader("Authorization", "Bearer " + phone.get("accessToken"));
        assertEquals(204, signedIn.post("/auth/me/password",
            Map.of("currentPassword", "correct horse battery", "newPassword", "a new password 1")).status());
        assertEquals(401, client.post("/auth/refresh", Map.of("refreshToken", phone.get("refreshToken"))).status());
        signIn(client, "eve@example.com", "a new password 1");
    }

    @Test
    void issuedApiKeysSignServicesInUntilRevoked(TestClient client, IssuedApiKeys keys, Db db) {
        TestResponse issued = client.as(TestUser.of("admin").roles("ADMIN"))
            .post("/api-keys", Map.of("name", "billing-sync", "service", "billing"));
        assertEquals(201, issued.status(), issued.body());
        String key = (String) issued.json(Map.class).get("key");
        String id = (String) issued.json(Map.class).get("id");
        assertTrue(key.startsWith("mk_"), key);
        assertEquals(0, db.query("select hash from marlin_api_keys where hash = ?", r -> r.getString(1), key).size(),
            "only the hash is stored");

        TestResponse report = client.withHeader("X-Api-Key", key).get("/reports");
        assertEquals(200, report.status(), report.body());
        assertEquals("reports for service:billing", report.json());
        assertEquals(Set.of("SERVICE"), keys.issuedTo("service:billing").getFirst().roles());

        assertEquals(204, client.as(TestUser.of("admin").roles("ADMIN")).delete("/api-keys/" + id).status());
        assertEquals(401, client.withHeader("X-Api-Key", key).get("/reports").status());
        assertEquals(404, client.as(TestUser.of("admin").roles("ADMIN")).delete("/api-keys/" + id).status());
        assertTrue(keys.details(id).orElseThrow().revokedAt() != null);
    }

    @Test
    void aRaceForTheSameEmailIsAConflictNotAnError(Db db) {
        DatabaseAccountStore store = new DatabaseAccountStore(db);
        java.time.Instant now = java.time.Instant.now();
        assertTrue(store.create(new Account("id-1", "race@example.com", "h", Set.of("A"), now, 0, null, false)));
        assertTrue(!store.create(new Account("id-2", "race@example.com", "h", Set.of(), now, 0, null, false)));
        assertEquals(Set.of("A"), store.findByEmail("race@example.com").orElseThrow().roles());
    }

    @Test
    void browsersSignInWithASessionCookie(TestClient client, Db db) {
        client.post("/auth/register", Map.of("email", "fay@example.com", "password", "correct horse battery"));
        TestResponse started = client.post("/auth/session", Map.of("email", "fay@example.com", "password", "correct horse battery"));
        assertEquals(200, started.status(), started.body());
        String cookie = started.header("Set-Cookie").orElseThrow().split(";")[0];
        String csrf = (String) started.json(Map.class).get("csrfToken");
        assertTrue(cookie.startsWith("__Host-session="), cookie);
        assertEquals(0, db.query("select id_hash from marlin_sessions where id_hash = ?", r -> r.getString(1),
            cookie.substring(cookie.indexOf('=') + 1)).size(), "only the hash is stored");

        TestClient browser = client.withHeader("Cookie", cookie);
        assertEquals("fay@example.com", browser.get("/auth/me").json(Map.class).get("email"));
        assertEquals(csrf, browser.get("/auth/session").json(Map.class).get("csrfToken"));
        assertEquals(403, browser.post("/auth/me/password",
            Map.of("currentPassword", "correct horse battery", "newPassword", "a new password 1")).status());
        assertEquals(204, browser.withHeader("X-CSRF-Token", csrf).delete("/auth/session").status());
        assertEquals(401, browser.get("/auth/me").status());
    }

    @Test
    void aWrongPasswordGetsNoCookie(TestClient client) {
        client.post("/auth/register", Map.of("email", "gus@example.com", "password", "correct horse battery"));
        TestResponse wrong = client.post("/auth/session", Map.of("email", "gus@example.com", "password", "wrong password"));
        assertEquals(401, wrong.status());
        assertTrue(wrong.header("Set-Cookie").isEmpty());
    }

    @Test
    void changingThePasswordEndsSessionsToo(TestClient client) {
        client.post("/auth/register", Map.of("email", "hep@example.com", "password", "correct horse battery"));
        TestResponse started = client.post("/auth/session", Map.of("email", "hep@example.com", "password", "correct horse battery"));
        String cookie = started.header("Set-Cookie").orElseThrow().split(";")[0];
        String csrf = (String) started.json(Map.class).get("csrfToken");
        TestClient browser = client.withHeader("Cookie", cookie).withHeader("X-CSRF-Token", csrf);
        assertEquals(204, browser.post("/auth/me/password",
            Map.of("currentPassword", "correct horse battery", "newPassword", "a new password 1")).status());
        assertEquals(401, browser.get("/auth/me").status());
    }

    @Test
    void aFormOnAnotherSiteCantSignIn(TestClient client) {
        client.post("/auth/register", Map.of("email", "ivy@example.com", "password", "correct horse battery"));
        TestResponse form = client.withHeader("Content-Type", "text/plain")
            .send("POST", "/auth/session", "{\"email\":\"ivy@example.com\",\"password\":\"correct horse battery\"}");
        assertEquals(415, form.status(), form.body());
    }

    @Test
    void signInsLockoutsAndCsrfRejectionsAreAuditedWithoutSecrets(TestClient client, RecordedAudit audit) {
        String id = (String) client.post("/auth/register", Map.of("email", "jo@example.com", "password", "correct horse battery"))
            .json(Map.class).get("id");
        for (int i = 0; i < 5; i++) {
            client.post("/auth/sign-in", Map.of("email", "jo@example.com", "password", "guess-" + i));
        }
        client.post("/auth/sign-in", Map.of("email", "jo@example.com", "password", "correct horse battery"));

        List<String> seen = audit.about(id).stream()
            .map(e -> e.action() + " " + e.outcome().label() + " " + e.details().getOrDefault("reason", "")).toList();
        String wrong = "account.sign-in failure wrong-password";
        // The fifth wrong password locks the account, then fails like the others.
        assertEquals(List.of("account.register success ", wrong, wrong, wrong, wrong, "account.locked denied ", wrong,
            "account.sign-in denied locked"), seen);
        AuditEvent attempt = audit.about(id).get(1);
        assertEquals("POST /auth/sign-in", attempt.request());
        assertEquals("127.0.0.1", attempt.ip());
        assertEquals("token", attempt.details().get("method"));

        client.post("/auth/sign-in", Map.of("email", "nobody@example.com", "password", "hunter2-hunter2"));
        AuditEvent unknown = audit.events.getLast();
        assertEquals("unknown-account", unknown.details().get("reason"));
        assertEquals(null, unknown.target());
        assertTrue(audit.events.stream().map(AuditEvent::toString)
                .noneMatch(e -> e.contains("example.com") || e.contains("guess-") || e.contains("hunter2") || e.contains("horse")),
            "no emails or passwords in audit events: " + audit.events);

        client.post("/auth/register", Map.of("email", "kim@example.com", "password", "correct horse battery"));
        TestResponse started = client.post("/auth/session", Map.of("email", "kim@example.com", "password", "correct horse battery"));
        String cookie = started.header("Set-Cookie").orElseThrow().split(";")[0];
        assertEquals(403, client.withHeader("Cookie", cookie).delete("/auth/session").status());
        AuditEvent csrf = audit.events.getLast();
        assertEquals("session.csrf-rejected", csrf.action());
        assertEquals("missing-token", csrf.details().get("reason"));
    }

    @Test
    void keyAndRoleChangesAreAudited(TestClient client, RecordedAudit audit, Accounts accounts) {
        String id = (String) client.post("/auth/register", Map.of("email", "lou@example.com", "password", "correct horse battery"))
            .json(Map.class).get("id");
        accounts.setRoles(id, Set.of("SUPPORT", "ADMIN"));
        accounts.setDisabled(id, true);
        assertEquals(List.of("account.register", "account.roles-change", "account.disabled", "account.sign-out-everywhere"),
            audit.about(id).stream().map(AuditEvent::action).toList());
        assertEquals("ADMIN SUPPORT", audit.about(id).get(1).details().get("roles"));

        TestResponse issued = client.as(TestUser.of("admin").roles("ADMIN"))
            .post("/api-keys", Map.of("name", "audit-sync", "service", "audit"));
        String keyId = (String) issued.json(Map.class).get("id");
        String key = (String) issued.json(Map.class).get("key");
        AuditEvent issuedEvent = audit.about(keyId).getFirst();
        assertEquals("api-key.issued", issuedEvent.action());
        assertEquals("admin", issuedEvent.actor());
        assertEquals("service:audit", issuedEvent.details().get("subject"));
        assertTrue(!issuedEvent.toString().contains(key), "the key itself is never recorded");
        client.as(TestUser.of("admin").roles("ADMIN")).delete("/api-keys/" + keyId);
        assertEquals("api-key.revoked", audit.about(keyId).getLast().action());

        assertEquals(403, client.as(TestUser.of("someone")).post("/api-keys", Map.of("name", "x", "service", "y")).status());
        AuditEvent denied = audit.events.getLast();
        assertEquals("access.denied", denied.action());
        assertEquals("someone", denied.actor());
    }

    private static Map<?, ?> signIn(TestClient client, String email, String password) {
        TestResponse response = client.post("/auth/sign-in", Map.of("email", email, "password", password));
        assertEquals(200, response.status(), response.body());
        Map<?, ?> tokens = response.json(Map.class);
        assertEquals("Bearer", tokens.get("tokenType"));
        return tokens;
    }
}
