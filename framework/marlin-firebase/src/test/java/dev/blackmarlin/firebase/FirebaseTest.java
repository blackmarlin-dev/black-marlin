package dev.blackmarlin.firebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.InMemoryAccountStore;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.firebase.app.FirebaseTestModule;
import dev.blackmarlin.oauth2.InMemoryExternalIdentityStore;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Firebase ID tokens, session cookies, the emulator, linked accounts and App Check (ADR 0063 phase 1). */
class FirebaseTest {

    private static final FakeFirebase FIREBASE = FakeFirebase.project("demo-shop", "123456789");

    private static TestApp start(FirebaseAuthenticator authenticator) {
        return TestApp.builder(FirebaseTestModule.class).override(FirebaseAuthenticator.class, authenticator)
            .override(AppCheck.class, FIREBASE.appCheck()).start();
    }

    private static TestClient bearer(TestApp app, String token) {
        return app.client().withHeader("Authorization", "Bearer " + token);
    }

    @Test
    void anIdTokenSignsInAsTheFirebaseUserWithCustomClaimRoles() {
        try (TestApp app = start(FIREBASE.authenticator().build())) {
            TestResponse me = bearer(app, FIREBASE.idToken("uid-ada")).get("/me");
            assertEquals(200, me.status(), me.body());
            assertEquals(Map.of("subject", "uid-ada", "uid", "uid-ada", "email", "uid-ada@example.com",
                "provider", "password"), me.json());

            assertEquals(403, bearer(app, FIREBASE.idToken("uid-ada")).get("/admin").status());
            String admin = FIREBASE.idToken("uid-bo", Map.of("roles", List.of("admin")));
            assertEquals(200, bearer(app, admin).get("/admin").status());
        }
    }

    @Test
    void forgedExpiredAndOtherProjectsTokensAreRefused() {
        try (TestApp app = start(FIREBASE.authenticator().build())) {
            FakeFirebase other = FakeFirebase.project("demo-shop", "123456789");
            TestResponse forged = bearer(app, other.idToken("uid-eve")).get("/me");
            assertEquals(401, forged.status());
            assertTrue(forged.body().contains("Invalid Firebase ID token: its signature doesn't match"), forged.body());

            FakeFirebase earlier = FakeFirebase.project("demo-shop", "123456789")
                .clock(Clock.offset(Clock.systemUTC(), Duration.ofHours(-2)));
            FirebaseAuthenticator trustsEarlier = earlier.authenticator().clock(Clock.systemUTC()).build();
            try (TestApp late = start(trustsEarlier)) {
                TestResponse expired = bearer(late, earlier.idToken("uid-ada")).get("/me");
                assertEquals(401, expired.status());
                assertTrue(expired.body().contains("Invalid Firebase ID token: the token expired."), expired.body());
            }

            // Another project's tokens are left to the app's other authenticators, and none knows them.
            TestResponse elsewhere = bearer(app, FakeFirebase.project("other-app", "1").idToken("uid-ada")).get("/me");
            assertEquals(401, elsewhere.status(), elsewhere.body());
        }
    }

    @Test
    void theAppsOwnTokensAndFirebaseTokensSignInSideBySide() {
        try (TestApp app = start(FIREBASE.authenticator().build())) {
            String own = dev.blackmarlin.security.Jwt.sign(Map.of("sub", "app-ada", "roles", List.of("admin"),
                "exp", now() + 600), FirebaseTestModule.SECRET);
            assertEquals(200, bearer(app, own).get("/admin").status());
            assertEquals(200, bearer(app, FIREBASE.idToken("uid-ada")).get("/me").status(), "after the app's own refused it");

            TestResponse neither = bearer(app, "not-a-token").get("/me");
            assertEquals(401, neither.status());
            assertTrue(neither.body().contains("Invalid bearer token: it isn't a signed JWT (header.payload.signature)."
                + " Invalid Firebase ID token: it isn't a signed JWT (header.payload.signature)."), neither.body());
        }
    }

    @Test
    void aSessionCookieSignsInForServerRenderedPages() {
        try (TestApp app = start(FIREBASE.authenticator().sessionCookie("__session").build())) {
            TestResponse me = app.client().withHeader("Cookie", "__session=" + FIREBASE.sessionCookie("uid-ada")).get("/me");
            assertEquals(200, me.status(), me.body());
            assertEquals("uid-ada", ((Map<?, ?>) me.json()).get("uid"));

            // An ID token isn't a session cookie: the issuer differs.
            TestResponse swapped = app.client().withHeader("Cookie", "__session=" + FIREBASE.idToken("uid-ada")).get("/me");
            assertEquals(401, swapped.status());
            assertTrue(swapped.body().contains("Invalid Firebase session cookie"), swapped.body());
        }
    }

    @Test
    void theAuthEmulatorsUnsignedTokensWorkInDevAndTestOnly() {
        String unsigned = enc(Map.of("alg", "none", "typ", "JWT")) + "." + enc(Map.of(
            "iss", "https://securetoken.google.com/demo-shop", "aud", "demo-shop", "sub", "uid-emu",
            "iat", now(), "auth_time", now(), "exp", now() + 3600,
            "firebase", Map.of("sign_in_provider", "password"))) + ".";
        try (TestApp app = start(FirebaseAuthenticator.builder().projectId("demo-shop").emulator("localhost:9099").build())) {
            TestResponse me = bearer(app, unsigned).get("/me");
            assertEquals(200, me.status(), me.body());
        }
        try (TestApp app = start(FIREBASE.authenticator().build())) {
            assertEquals(401, bearer(app, unsigned).get("/me").status(), "unsigned tokens without the emulator");
        }

        Config prod = Config.load(Path.of("build/no-config"), new String[] {"--marlin.firebase.project-id=demo-shop",
            "--marlin.firebase.auth-emulator-host=localhost:9099"}, Map.of(), getClass().getClassLoader());
        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> FirebaseAuthenticator.builder().fromConfig(prod).build());
        assertEquals("FIREBASE_AUTH_EMULATOR_HOST is set (localhost:9099), and the Auth emulator's tokens aren't signed,"
            + " so anyone could sign in as anyone. Unset FIREBASE_AUTH_EMULATOR_HOST outside the dev and test profiles.",
            refused.getMessage());
    }

    @Test
    void linkedAccountsAreFoundOrMadeOnFirstSignIn() {
        InMemoryAccountStore store = new InMemoryAccountStore();
        Accounts accounts = Accounts.builder(store, store).secret("test-only-secret-not-for-production-0123456789").build();
        InMemoryExternalIdentityStore identities = new InMemoryExternalIdentityStore();
        FirebaseAuthenticator linked = FIREBASE.authenticator().linkAccounts(accounts, identities).build();
        accounts.register("taken@example.com", "correct horse battery");
        try (TestApp app = start(linked)) {
            Map<?, ?> first = (Map<?, ?>) bearer(app, FIREBASE.idToken("uid-ada")).get("/me").json();
            String accountId = accounts.findByEmail("uid-ada@example.com").orElseThrow().id();
            assertEquals(accountId, first.get("subject"));
            assertEquals("uid-ada", first.get("uid"));
            assertEquals(first, bearer(app, FIREBASE.idToken("uid-ada")).get("/me").json(), "the same account again");

            TestResponse unverified = bearer(app, FIREBASE.idToken("uid-bo", Map.of("email", "bo@example.com",
                "email_verified", false))).get("/me");
            assertEquals(403, unverified.status());
            assertTrue(unverified.body().contains("This Firebase user has no verified email, so no account can be made for it."
                + " Verify the email in Firebase (sendEmailVerification()), then sign in again."), unverified.body());

            TestResponse taken = bearer(app, FIREBASE.idToken("uid-cy", Map.of("email", "taken@example.com",
                "email_verified", true))).get("/me");
            assertEquals(409, taken.status());
            linked.link(accounts.findByEmail("taken@example.com").orElseThrow().id(),
                FIREBASE.idToken("uid-cy", Map.of("email", "taken@example.com", "email_verified", true)));
            assertEquals(200, bearer(app, FIREBASE.idToken("uid-cy")).get("/me").status(), "linked by the signed-in owner");
        }
    }

    @Test
    void appCheckLetsOnlyTheGenuineAppThrough() {
        try (TestApp app = start(FIREBASE.authenticator().build())) {
            TestResponse missing = app.client().post("/orders", Map.of());
            assertEquals(401, missing.status());
            assertTrue(missing.body().contains("This route needs an App Check token. Send the X-Firebase-AppCheck header with"
                + " a token from Firebase App Check's getToken() in the client."), missing.body());

            TestResponse forged = app.client().withHeader(AppCheck.HEADER,
                FakeFirebase.project("demo-shop", "123456789").appCheckToken("1:123456789:android:abc")).post("/orders", Map.of());
            assertEquals(401, forged.status());
            assertTrue(forged.body().contains("Invalid App Check token"), forged.body());

            TestResponse ok = app.client().withHeader(AppCheck.HEADER, FIREBASE.appCheckToken("1:123456789:android:abc"))
                .post("/orders", Map.of());
            assertEquals(200, ok.status(), ok.body());
            assertEquals(Map.of("app", "1:123456789:android:abc"), ok.json());
        }
    }

    @Test
    void limitedUseTokensAreSpentAtFirebaseOnce() throws Exception {
        try (StubServer google = StubServer.start()) {
            google.on("POST", "/token").reply(200, Map.of("access_token", "test-access-token", "expires_in", 3600));
            google.on("POST", "/v1beta/projects/demo-shop:verifyAppCheckToken").reply(200, Map.of("alreadyConsumed", false))
                .reply(200, Map.of("alreadyConsumed", true));
            FirebaseCredentials credentials = FirebaseCredentials.serviceAccount(serviceAccount(google.url() + "/token"),
                java.net.http.HttpClient.newHttpClient(), Clock.systemUTC());
            AppCheck appCheck = FIREBASE.appCheck();
            LimitedUseAppCheck once = LimitedUseAppCheck.builder(appCheck).projectId("demo-shop")
                .credentials(credentials).api(google.url()).build();
            String token = FIREBASE.appCheckToken("1:123456789:ios:def");
            try (TestApp app = TestApp.builder(FirebaseTestModule.class).override(AppCheck.class, appCheck)
                .override(LimitedUseAppCheck.class, once).start()) {
                TestResponse paid = app.client().withHeader(AppCheck.HEADER, token).post("/payments", Map.of());
                assertEquals(200, paid.status(), paid.body());
                StubServer.Request spent = google.lastRequest();
                assertEquals("Bearer test-access-token", spent.header("Authorization").orElseThrow());
                assertEquals(Map.of("app_check_token", token), Json.parse(spent.text()));
                StubServer.Request grant = google.requests().getFirst();
                assertTrue(grant.text().startsWith(
                    "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion="), grant.text());

                TestResponse replayed = app.client().withHeader(AppCheck.HEADER, token).post("/payments", Map.of());
                assertEquals(401, replayed.status());
                assertTrue(replayed.body().contains("This App Check token was already used, and this route takes each limited-use"
                    + " token once. Get a new one with getLimitedUseToken() and send the request again."), replayed.body());
            }
            assertEquals(1, google.requests().stream().filter(r -> r.path().equals("/token")).count(), "the access token is reused");
        }
    }

    @Test
    void theDevUiListsChecksWithoutTokens() {
        try (TestApp app = TestApp.builder(FirebaseTestModule.class)
            .override(FirebaseAuthenticator.class, FIREBASE.authenticator().build())
            .override(AppCheck.class, FIREBASE.appCheck()).property("marlin.dev.enabled", "true").start()) {
            String token = FIREBASE.idToken("uid-ada");
            bearer(app, token).get("/me");
            bearer(app, FakeFirebase.project("demo-shop", "1").idToken("uid-eve")).get("/me");
            app.client().post("/orders", Map.of());
            TestResponse status = app.client().get("/_marlin/api/firebase");
            assertEquals(200, status.status(), status.body());
            Map<?, ?> body = (Map<?, ?>) status.json();
            assertEquals("demo-shop", body.get("projectId"));
            assertEquals(true, body.get("signIn"));
            assertEquals(true, body.get("appCheck"));
            List<?> checks = (List<?>) body.get("checks");
            assertEquals(3, checks.size(), checks.toString());
            assertFalse(status.body().contains(token.substring(token.lastIndexOf('.') + 1)), "no token in the Dev UI");
            assertEquals("app-check", ((Map<?, ?>) checks.getFirst()).get("kind"), "a missing App Check token too");
            assertEquals(false, ((Map<?, ?>) checks.get(1)).get("ok"));
            assertEquals("uid-ada", ((Map<?, ?>) checks.get(2)).get("who"));
        }
    }

    private static long now() {
        return java.time.Instant.now().getEpochSecond();
    }

    private static String enc(Map<String, Object> json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Json.write(json).getBytes(StandardCharsets.UTF_8));
    }

    /** A service account key file like the Firebase console's, with a key made for this test. */
    private static String serviceAccount(String tokenUri) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(
            generator.generateKeyPair().getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        return Json.write(Map.of("type", "service_account", "project_id", "demo-shop", "private_key_id", "test-key-1",
            "private_key", pem, "client_email", "firebase-adminsdk@demo-shop.iam.gserviceaccount.com", "token_uri", tokenUri));
    }
}
