package dev.blackmarlin.firebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.access.AccessNames;
import dev.blackmarlin.access.DatabaseAccessSource;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.firebase.app.FirebaseTestModule;
import dev.blackmarlin.oauth2.ExternalIdentity;
import dev.blackmarlin.oauth2.InMemoryExternalIdentityStore;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Custom tokens, session cookies, users, check-revoked and roles copied into claims (ADR 0063 phase 3). */
class FirebaseAuthTest {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");
    private static final String BASE = "/v1/projects/demo-shop";

    private StubServer google;
    private KeyPair keys;

    @BeforeEach
    void start() throws Exception {
        google = StubServer.start();
        google.on("POST", "/token").reply(200, Map.of("access_token", "test-access-token", "expires_in", 3600));
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
    }

    @AfterEach
    void stop() {
        google.close();
    }

    private FirebaseCredentials key() {
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(keys.getPrivate().getEncoded())
            + "\n-----END PRIVATE KEY-----\n";
        return FirebaseCredentials.serviceAccount(Json.write(Map.of("type", "service_account", "private_key", pem,
            "private_key_id", "key-1", "client_email", "firebase-adminsdk@demo-shop.iam.gserviceaccount.com",
            "token_uri", google.url() + "/token")), HttpClient.newHttpClient(), Clock.systemUTC());
    }

    private FirebaseAuth rest(FirebaseCredentials credentials) {
        return FirebaseAuth.builder().projectId("demo-shop").credentials(credentials).api(google.url())
            .clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();
    }

    private static Map<?, ?> part(String jwt, int index) {
        return (Map<?, ?>) Json.parse(new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[index]), StandardCharsets.UTF_8));
    }

    @Test
    void aCustomTokenIsSignedByTheServiceAccountForIdentityToolkit() throws Exception {
        String token = rest(key()).customToken("uid-ada", Map.of("plan", "pro"));

        Map<?, ?> claims = part(token, 1);
        assertEquals("firebase-adminsdk@demo-shop.iam.gserviceaccount.com", claims.get("iss"));
        assertEquals(claims.get("iss"), claims.get("sub"));
        assertEquals(FirebaseAuth.AUDIENCE, claims.get("aud"));
        assertEquals("uid-ada", claims.get("uid"));
        assertEquals(Map.of("plan", "pro"), claims.get("claims"));
        assertEquals(NOW.getEpochSecond() + 3600, ((Number) claims.get("exp")).longValue());
        assertEquals("key-1", part(token, 0).get("kid"));
        String[] parts = token.split("\\.");
        Signature rsa = Signature.getInstance("SHA256withRSA");
        rsa.initVerify(keys.getPublic());
        rsa.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(rsa.verify(Base64.getUrlDecoder().decode(parts[2])), "signed with the service account's key");

        IllegalArgumentException reserved = assertThrows(IllegalArgumentException.class,
            () -> rest(key()).customToken("uid-ada", Map.of("sub", "someone-else")));
        assertEquals("A custom token can't set the claim sub, which Firebase sets itself. Name it something else, such as"
            + " app_sub.", reserved.getMessage());
        IllegalArgumentException big = assertThrows(IllegalArgumentException.class,
            () -> rest(key()).customToken("uid-ada", Map.of("notes", "x".repeat(1000))));
        assertEquals("A custom token's claims are 1012 characters of JSON, and Firebase takes 1000 at most. Keep roles and"
            + " ids in claims, and the rest in the app's own tables.", big.getMessage());
    }

    @Test
    void onGoogleCloudTheIamApiSignsAndARefusalNamesTheRole() {
        google.on("GET", "/meta/email").replyText(200, "shop-api@demo-shop.iam.gserviceaccount.com", "text/plain");
        google.on("GET", "/meta/token").reply(200, Map.of("access_token", "metadata-token", "expires_in", 3600));
        String sign = "/v1/projects/-/serviceAccounts/shop-api%40demo-shop.iam.gserviceaccount.com:signJwt";
        google.on("POST", sign).reply(200, Map.of("keyId", "k", "signedJwt", "signed.by.iam"));
        FirebaseCredentials metadata = FirebaseCredentials.metadataServer(HttpClient.newHttpClient(), Clock.systemUTC(),
            google.url() + "/meta/", google.url());

        assertEquals("signed.by.iam", rest(metadata).customToken("uid-ada"));
        Map<?, ?> payload = (Map<?, ?>) Json.parse((String) google.lastRequest().json(Map.class).get("payload"));
        assertEquals("shop-api@demo-shop.iam.gserviceaccount.com", payload.get("iss"));
        assertEquals("Bearer metadata-token", google.lastRequest().header("Authorization").orElseThrow());

        google.on("POST", sign).reply(403, Map.of("error", Map.of("message", "Permission denied")));
        HttpStatusException refused = assertThrows(HttpStatusException.class, () -> rest(metadata).customToken("uid-ada"));
        assertEquals("Google refused to sign a token as shop-api@demo-shop.iam.gserviceaccount.com. Grant that service"
            + " account the Service Account Token Creator role on itself (IAM, Service accounts), or set"
            + " FIREBASE_CREDENTIALS to a key.", refused.getMessage());
    }

    @Test
    void usersAreReadAndChangedThroughIdentityToolkit() {
        google.on("POST", BASE + "/accounts:lookup").reply(200, Map.of("users", List.of(Map.of(
            "localId", "uid-ada", "email", "ada@example.com", "emailVerified", true, "disabled", false,
            "customAttributes", "{\"roles\":[\"admin\"]}", "validSince", "1798790400", "createdAt", "1798790400000",
            "providerUserInfo", List.of(Map.of("providerId", "google.com"))))));
        google.on("POST", BASE + "/accounts:update").reply(200, Map.of("localId", "uid-ada"));
        google.on("POST", BASE + "/accounts:delete").reply(400, Map.of("error", Map.of("code", 400,
            "message", "USER_NOT_FOUND")));
        FirebaseUsers users = rest(key()).users();

        FirebaseUsers.User ada = users.get("uid-ada").orElseThrow();
        assertEquals(Map.of("roles", List.of("admin")), ada.customClaims());
        assertEquals(Instant.ofEpochSecond(1798790400), ada.tokensValidAfter());
        assertEquals(Instant.ofEpochMilli(1798790400000L), ada.createdAt());
        assertEquals(List.of("google.com"), ada.providers());
        assertTrue(ada.emailVerified());

        users.revokeTokens("uid-ada");
        assertEquals(Map.of("localId", "uid-ada", "validSince", String.valueOf(NOW.getEpochSecond())),
            google.lastRequest().json(Map.class));
        assertEquals("Bearer test-access-token", google.lastRequest().header("Authorization").orElseThrow());
        users.mergeClaims("uid-ada", Map.of("plan", "pro"));
        assertEquals(Map.of("localId", "uid-ada", "customAttributes", "{\"roles\":[\"admin\"],\"plan\":\"pro\"}"),
            google.lastRequest().json(Map.class), "the other claims are kept");
        assertFalse(users.delete("uid-gone"));

        google.on("POST", BASE + "/accounts:update").reply(403, Map.of("error", Map.of("message", "PERMISSION_DENIED")));
        HttpStatusException denied = assertThrows(HttpStatusException.class, () -> users.disable("uid-ada"));
        assertEquals(503, denied.status());
        assertEquals("Firebase Authentication answered 403 (PERMISSION_DENIED). Give the service account the Firebase"
            + " Authentication Admin role.", denied.getMessage());
    }

    @Test
    void aSessionCookieIsMadeFromAFreshIdToken() {
        google.on("POST", BASE + ":createSessionCookie").reply(200, Map.of("sessionCookie", "cookie.value.signed"));
        FirebaseAuth auth = rest(key());

        assertEquals("cookie.value.signed", auth.sessionCookie("id.token.here", Duration.ofDays(5)));
        assertEquals(Map.of("idToken", "id.token.here", "validDuration", 432000L), google.lastRequest().json(Map.class));

        google.on("POST", BASE + ":createSessionCookie").reply(400, Map.of("error", Map.of("message",
            "INVALID_ID_TOKEN")));
        HttpStatusException stale = assertThrows(HttpStatusException.class,
            () -> auth.sessionCookie("old.token", Duration.ofDays(5)));
        assertEquals(401, stale.status());
        assertEquals("Firebase refused the ID token (INVALID_ID_TOKEN). Sign in again in the client and send the new ID"
            + " token; session cookies are made from tokens signed in the last 5 minutes.", stale.getMessage());
        IllegalArgumentException tooLong = assertThrows(IllegalArgumentException.class,
            () -> auth.sessionCookie("id.token.here", Duration.ofDays(30)));
        assertEquals("A session cookie lasts from 5 minutes to 2 weeks, not PT720H.", tooLong.getMessage());
    }

    @Test
    void theEmulatorIsCalledAsOwnerAndItsCustomTokensArentSigned() {
        google.on("POST", "/identitytoolkit.googleapis.com" + BASE + "/accounts:update").reply(200, Map.of());
        String host = google.url().replace("http://", "");
        FirebaseAuth auth = FirebaseAuth.builder().projectId("demo-shop").emulator(host).build();

        auth.users().disable("uid-ada");
        assertEquals("Bearer owner", google.lastRequest().header("Authorization").orElseThrow());
        String token = auth.customToken("uid-ada");
        assertEquals("none", part(token, 0).get("alg"));
        assertTrue(token.endsWith("."));
    }

    @Test
    void checkRevokedRefusesDeletedDisabledAndRevokedUsers() {
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        FakeFirebase firebase = FakeFirebase.project("demo-shop", "1").clock(clock);
        FirebaseUsers users = firebase.auth().build().users();
        FirebaseAuthenticator auth = firebase.authenticator().checkRevoked(users).build();
        String token = firebase.idToken("uid-ada");

        assertEquals("uid-ada", auth.verifyIdToken(token).get("sub"));
        now.set(NOW.plusSeconds(60));
        users.revokeTokens("uid-ada");
        assertEquals("This Firebase ID token was revoked: the user's sessions were ended after they signed in. Sign in"
            + " again.", assertThrows(HttpStatusException.class, () -> auth.verifyIdToken(token)).getMessage());
        String fresh = firebase.idToken("uid-ada");
        assertEquals("uid-ada", auth.verifyIdToken(fresh).get("sub"), "a new sign-in works");

        users.disable("uid-ada");
        assertEquals("This Firebase user is disabled, so their Firebase ID token isn't accepted. Enable them in the"
            + " Firebase console or with users().enable(uid).",
            assertThrows(HttpStatusException.class, () -> auth.verifyIdToken(fresh)).getMessage());
        users.enable("uid-ada");
        assertEquals("uid-ada", auth.verifyIdToken(fresh).get("sub"));
        assertTrue(users.delete("uid-ada"));
        assertEquals("This Firebase ID token is for a Firebase user who was deleted.",
            assertThrows(HttpStatusException.class, () -> auth.verifyIdToken(fresh)).getMessage());
    }

    @Test
    void claimsSetForAUserAreInTheirNextIdTokenAndGiveRoles() {
        FakeFirebase firebase = FakeFirebase.project("demo-shop", "123456789");
        FirebaseAuth admin = firebase.auth().build();
        try (TestApp app = TestApp.builder(FirebaseTestModule.class)
            .override(FirebaseAuthenticator.class, firebase.authenticator().build()).start()) {
            String before = firebase.idToken("uid-ada");
            assertEquals(403, app.client().withHeader("Authorization", "Bearer " + before).get("/admin").status());
            admin.users().setClaims("uid-ada", Map.of("roles", List.of("admin")));
            String after = firebase.idToken("uid-ada");
            assertEquals(200, app.client().withHeader("Authorization", "Bearer " + after).get("/admin").status());
        }
        String cookie = admin.sessionCookie(firebase.idToken("uid-ada"), Duration.ofHours(1));
        assertEquals("https://session.firebase.google.com/demo-shop", part(cookie, 1).get("iss"));
        assertEquals("uid-ada", firebase.authenticator().sessionCookie("__session").build().verifySessionCookie(cookie)
            .get("sub"));
    }

    @Test
    void checkRevokedInConfigAsksTheAppsFirebaseAuthAndTheDevUiListsUserChanges() {
        FakeFirebase firebase = FakeFirebase.project("demo-shop", "123456789");
        FirebaseAuth admin = firebase.auth().build();
        try (TestApp app = TestApp.builder(FirebaseTestModule.class)
            .property("marlin.firebase.auth.check-revoked", "true").property("marlin.dev.enabled", "true")
            .override(FirebaseAuth.class, admin).start()) {
            FirebaseAuthenticator auth = app.get(FirebaseAuthenticator.class);
            assertTrue(auth.checksRevoked());
            firebase.idToken("uid-ada");
            admin.users().disable("uid-ada");
            Map<?, ?> body = (Map<?, ?>) app.client().get("/_marlin/api/firebase").json();
            assertEquals(true, body.get("users"));
            assertEquals(true, body.get("checkRevoked"));
            Map<?, ?> disabled = (Map<?, ?>) ((List<?>) body.get("checks")).getFirst();
            assertEquals(List.of("user-disable", "uid-ada", true),
                List.of(disabled.get("kind"), disabled.get("who"), disabled.get("ok")));
        }
    }

    @Test
    void rolesGrantedWithMarlinAccessAreCopiedIntoClaims() throws Exception {
        FakeFirebase firebase = FakeFirebase.project("demo-shop", "1");
        FirebaseUsers users = firebase.auth().build().users();
        firebase.idToken("uid-ada");
        users.setClaims("uid-ada", Map.of("plan", "pro"));
        InMemoryExternalIdentityStore identities = new InMemoryExternalIdentityStore();
        identities.link(new ExternalIdentity("firebase", "uid-bo", "acc-bo", "bo@example.com", NOW));
        firebase.idToken("uid-bo");
        Db db = accessDatabase();
        DatabaseAccessSource byUid = access(db).onRolesChanged(RoleClaims.mirror(users)).build();
        DatabaseAccessSource byAccount = access(db).onRolesChanged(RoleClaims.mirror(users).claim("app_roles")
            .linkedAccounts(identities)).build();

        byUid.admin().grantRole("uid-ada", "SUPPORT");
        byUid.admin().grantRole("uid-ada", "ADMIN");
        assertEquals(Map.of("plan", "pro", "roles", List.of("ADMIN", "SUPPORT")),
            users.get("uid-ada").orElseThrow().customClaims(), "the other claims are kept");
        byAccount.admin().grantRole("acc-bo", "SUPPORT");
        assertEquals(Map.of("app_roles", List.of("SUPPORT")), users.get("uid-bo").orElseThrow().customClaims());
        byAccount.admin().grantRole("acc-without-firebase", "SUPPORT");   // no identity: skipped
    }

    private static DatabaseAccessSource.Builder access(Db db) {
        return DatabaseAccessSource.builder(db).syncNames(false).names(new AccessNames(Set.of(), Set.of(), Map.of()));
    }

    private static Db accessDatabase() throws Exception {
        Db db = Db.builder().url("jdbc:h2:mem:firebase-access-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
        try (InputStream in = DatabaseAccessSource.class.getResourceAsStream("marlin_access.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        }
        return db;
    }
}
