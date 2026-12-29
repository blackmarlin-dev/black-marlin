package dev.blackmarlin.firebase;

import dev.blackmarlin.security.Jwt;
import dev.blackmarlin.security.JwtAlgorithm;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Firebase for tests: ID tokens, session cookies and App Check tokens signed with a key made for
 * the test, and an authenticator and App Check guard that trust it. Nothing calls Google.
 *
 * <pre>{@code
 * FakeFirebase firebase = FakeFirebase.project("demo-shop", "123456789");
 * TestApp app = TestApp.builder(AppModule.class)
 *     .override(FirebaseAuthenticator.class, firebase.authenticator().build())
 *     .start();
 * app.client().withHeader("Authorization", "Bearer " + firebase.idToken("uid-ada")).get("/me");
 * }</pre>
 */
public final class FakeFirebase {

    private final String projectId;
    private final String projectNumber;
    private final KeyPair keys;
    private Clock clock = Clock.systemUTC();

    private FakeFirebase(String projectId, String projectNumber) {
        this.projectId = projectId;
        this.projectNumber = projectNumber;
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            this.keys = generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A fake project; the number is for App Check tokens. */
    public static FakeFirebase project(String projectId, String projectNumber) {
        return new FakeFirebase(projectId, projectNumber);
    }

    /** The clock tokens are issued by. Default the system clock. */
    public FakeFirebase clock(Clock clock) {
        this.clock = clock;
        return this;
    }

    /** An authenticator for this project that trusts the fake's tokens; add options before {@code build()}. */
    public FirebaseAuthenticator.Builder authenticator() {
        return FirebaseAuthenticator.builder().projectId(projectId).publicKey(keys.getPublic()).clock(clock);
    }

    /** An App Check guard for this project that trusts the fake's tokens. */
    public AppCheck appCheck() {
        return AppCheck.builder().projectNumber(projectNumber).publicKey(keys.getPublic()).clock(clock).build();
    }

    /** An ID token for a user who signed in with an email and password, verified, an hour long. */
    public String idToken(String uid) {
        return idToken(uid, Map.of("email", uid + "@example.com", "email_verified", true));
    }

    /**
     * An ID token for this user, with these claims added, such as custom claims
     * ({@code "roles", List.of("admin")}) or {@code email}.
     */
    public String idToken(String uid, Map<String, Object> claims) {
        return token("https://securetoken.google.com/" + projectId, projectId, uid, claims);
    }

    /** A session cookie's value for this user. */
    public String sessionCookie(String uid) {
        return token("https://session.firebase.google.com/" + projectId, projectId, uid,
            Map.of("email", uid + "@example.com", "email_verified", true));
    }

    /** An App Check token for this app id, such as {@code 1:123456789:android:abc}. */
    public String appCheckToken(String appId) {
        long now = clock.instant().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", "https://firebaseappcheck.googleapis.com/" + projectNumber);
        claims.put("aud", java.util.List.of("projects/" + projectNumber, "projects/" + projectId));
        claims.put("sub", appId);
        claims.put("iat", now);
        claims.put("exp", now + 3600);
        return Jwt.sign(claims, JwtAlgorithm.RS256, keys.getPrivate(), "fake-app-check");
    }

    private String token(String issuer, String audience, String uid, Map<String, Object> extra) {
        long now = clock.instant().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("aud", audience);
        claims.put("auth_time", now);
        claims.put("user_id", uid);
        claims.put("sub", uid);
        claims.put("iat", now);
        claims.put("exp", now + 3600);
        claims.put("firebase", Map.of("sign_in_provider", "password", "identities", Map.of()));
        claims.putAll(extra);
        return Jwt.sign(claims, JwtAlgorithm.RS256, keys.getPrivate(), "fake-firebase");
    }
}
