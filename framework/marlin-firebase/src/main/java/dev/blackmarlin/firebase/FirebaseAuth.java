package dev.blackmarlin.firebase;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Firebase Authentication's server calls, through its REST API: custom tokens, session cookies and
 * {@link #users()}. Everything here acts as the project's service account, so it needs
 * credentials ({@link FirebaseCredentials}); checking tokens doesn't ({@link FirebaseAuthenticator}).
 *
 * <pre>{@code
 * @Provides
 * static FirebaseAuth firebaseAuth(Config config) {
 *     return FirebaseAuth.builder().fromConfig(config).build();
 * }
 * }</pre>
 */
public final class FirebaseAuth {

    static final String API = "https://identitytoolkit.googleapis.com";
    static final String AUDIENCE = "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit";
    /** Claims a custom token can't carry, since Firebase sets them itself. */
    static final Set<String> RESERVED = Set.of("acr", "amr", "at_hash", "aud", "auth_time", "azp", "cnf", "c_hash", "exp",
        "firebase", "iat", "iss", "jti", "nbf", "nonce", "sub");

    /** Sends one call to Identity Toolkit: the REST API, or {@link FakeFirebase} in tests. */
    interface Backend {
        Map<String, Object> call(String method, Map<String, Object> body);
    }

    private final String projectId;
    private final FirebaseCredentials credentials;
    private final Clock clock;
    private final Backend backend;
    private final FakeFirebase fake;
    private final boolean emulator;
    private final FirebaseUsers users;
    final FirebaseActivity activity;

    private FirebaseAuth(Builder b) {
        this.projectId = b.projectId;
        this.credentials = b.credentials;
        this.clock = b.clock;
        this.fake = b.fake;
        this.emulator = b.emulatorHost != null;
        this.activity = new FirebaseActivity(b.clock);
        HttpClient http = b.http != null ? b.http : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String api = b.emulatorHost != null ? "http://" + b.emulatorHost + "/identitytoolkit.googleapis.com" : b.api;
        this.backend = b.fake != null ? b.fake.backend(projectId) : new Rest(http, api + "/v1/projects/" + projectId, credentials,
            b.emulatorHost != null);
        this.users = new FirebaseUsers(this.backend, b.clock, activity);
    }

    public static Builder builder() {
        return new Builder();
    }

    public String projectId() {
        return projectId;
    }

    /** Get users, disable or delete them, revoke their tokens, and set their custom claims. */
    public FirebaseUsers users() {
        return users;
    }

    /** A custom token for this user, for the client SDK's {@code signInWithCustomToken}. */
    public String customToken(String uid) {
        return customToken(uid, Map.of());
    }

    /**
     * A custom token for this user, with claims that appear in the ID tokens Firebase then issues
     * and in security rules as {@code request.auth.token}. It's good for an hour, to sign in with.
     */
    public String customToken(String uid, Map<String, Object> claims) {
        if (uid == null || uid.isBlank() || uid.length() > 128) {
            throw new IllegalArgumentException("A custom token's uid is 1 to 128 characters, not "
                + (uid == null ? "null" : uid.length() + " characters") + ".");
        }
        checkClaims(claims, "A custom token");
        long now = clock.instant().getEpochSecond();
        Map<String, Object> token = new LinkedHashMap<>();
        String email = fake != null ? "firebase-adminsdk@" + projectId + ".iam.gserviceaccount.com"
            : emulator ? "firebase-auth-emulator@example.com" : credentials.serviceAccountEmail();
        token.put("iss", email);
        token.put("sub", email);
        token.put("aud", AUDIENCE);
        token.put("iat", now);
        token.put("exp", now + 3600);
        token.put("uid", uid);
        if (!claims.isEmpty()) {
            token.put("claims", claims);
        }
        String signed = fake != null ? fake.signCustomToken(token)
            : emulator ? unsigned(token) : credentials.signJwt(token);
        activity.ok("custom-token", uid);
        return signed;
    }

    /**
     * Exchanges a fresh ID token for a session cookie's value, for server-rendered apps that sign
     * users in with a cookie. Set it as an {@code HttpOnly}, {@code Secure} cookie named as
     * {@code marlin.firebase.auth.session-cookie}; {@link FirebaseAuthenticator} then accepts it.
     *
     * @param validFor from 5 minutes to 2 weeks
     * @throws HttpStatusException 401 when Firebase refuses the ID token
     */
    public String sessionCookie(String idToken, Duration validFor) {
        if (validFor.compareTo(Duration.ofMinutes(5)) < 0 || validFor.compareTo(Duration.ofDays(14)) > 0) {
            throw new IllegalArgumentException("A session cookie lasts from 5 minutes to 2 weeks, not " + validFor + ".");
        }
        Map<String, Object> answer;
        try {
            answer = backend.call(":createSessionCookie", Map.of("idToken", idToken, "validDuration", validFor.toSeconds()));
        } catch (FirebaseUsers.Refused e) {
            activity.failed("make-session-cookie", e.code);
            throw HttpStatusException.unauthorized("Firebase refused the ID token (" + e.code + "). Sign in again in the"
                + " client and send the new ID token; session cookies are made from tokens signed in the last 5 minutes.");
        }
        if (!(answer.get("sessionCookie") instanceof String cookie)) {
            throw new HttpStatusException(502, "Firebase's answer to createSessionCookie has no sessionCookie.");
        }
        activity.ok("make-session-cookie", Claims.part(cookie, 1).map(c -> String.valueOf(c.get("sub"))).orElse(""));
        return cookie;
    }

    /** Claims Firebase would refuse: reserved names, or more than 1000 characters of JSON. */
    static void checkClaims(Map<String, Object> claims, String what) {
        for (String name : claims.keySet()) {
            if (RESERVED.contains(name)) {
                throw new IllegalArgumentException(what + " can't set the claim " + name + ", which Firebase sets itself."
                    + " Name it something else, such as app_" + name + ".");
            }
        }
        int size = Json.write(claims).length();
        if (size > 1000) {
            throw new IllegalArgumentException(what + "'s claims are " + size + " characters of JSON, and Firebase takes"
                + " 1000 at most. Keep roles and ids in claims, and the rest in the app's own tables.");
        }
    }

    private static String unsigned(Map<String, Object> claims) {
        java.util.Base64.Encoder base64 = java.util.Base64.getUrlEncoder().withoutPadding();
        return base64.encodeToString(Json.write(Map.of("alg", "none", "typ", "JWT")).getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + "." + base64.encodeToString(Json.write(claims).getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".";
    }

    /** Identity Toolkit over HTTP, as the service account; the emulator takes {@code Bearer owner}. */
    private record Rest(HttpClient http, String base, FirebaseCredentials credentials, boolean emulator) implements Backend {
        @Override
        public Map<String, Object> call(String method, Map<String, Object> body) {
            String url = base + (method.startsWith(":") ? method : "/" + method);
            HttpResponse<String> response;
            try {
                response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + (emulator ? "owner" : credentials.accessToken()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build(), HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                throw new HttpStatusException(503, "Firebase Authentication can't be reached: " + e.getMessage() + ".");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new HttpStatusException(503, "Interrupted while calling Firebase Authentication.");
            }
            Object parsed;
            try {
                parsed = response.body().isBlank() ? Map.of() : Json.parse(response.body());
            } catch (RuntimeException e) {
                parsed = Map.of();
            }
            if (response.statusCode() == 200 && parsed instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> answer = (Map<String, Object>) map;
                return answer;
            }
            String code = parsed instanceof Map<?, ?> map && map.get("error") instanceof Map<?, ?> error
                && error.get("message") instanceof String m ? m : "HTTP " + response.statusCode();
            if (response.statusCode() == 400) {
                throw new FirebaseUsers.Refused(code);
            }
            throw new HttpStatusException(response.statusCode() == 403 ? 503 : 502, "Firebase Authentication answered "
                + response.statusCode() + " (" + code + ")" + (response.statusCode() == 403 ? ". Give the service account"
                + " the Firebase Authentication Admin role." : "."));
        }
    }

    public static final class Builder {
        private String projectId;
        private FirebaseCredentials credentials;
        private HttpClient http;
        private Clock clock = Clock.systemUTC();
        private String api = API;
        private String emulatorHost;
        private boolean devOrTest;
        private FakeFirebase fake;

        private Builder() {
        }

        public Builder projectId(String projectId) {
            this.projectId = projectId;
            return this;
        }

        public Builder credentials(FirebaseCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        public Builder httpClient(HttpClient client) {
            this.http = client;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** Where Identity Toolkit is, for tests. */
        public Builder api(String api) {
            this.api = api;
            return this;
        }

        /** Call the Auth emulator at this host, such as {@code localhost:9099}. Dev and test only. */
        public Builder emulator(String host) {
            this.emulatorHost = host;
            this.devOrTest = true;
            return this;
        }

        Builder fake(FakeFirebase fake) {
            this.fake = fake;
            return this;
        }

        /**
         * Reads {@code marlin.firebase.project-id}, the credentials as
         * {@link FirebaseCredentials#fromConfig}, and {@code marlin.firebase.auth-emulator-host}.
         */
        public Builder fromConfig(Config config) {
            config.get("marlin.firebase.project-id").filter(v -> !v.isBlank()).ifPresent(this::projectId);
            credentials = FirebaseCredentials.fromConfig(config);
            config.get("marlin.firebase.auth-emulator-host").filter(v -> !v.isBlank()).ifPresent(v -> emulatorHost = v);
            devOrTest = config.hasProfile("dev") || config.hasProfile("test");
            return this;
        }

        public FirebaseAuth build() {
            if (projectId == null || projectId.isBlank()) {
                throw new IllegalStateException("FirebaseAuth needs the Firebase project id: set marlin.firebase.project-id.");
            }
            if (emulatorHost != null && !devOrTest) {
                throw new IllegalStateException("FIREBASE_AUTH_EMULATOR_HOST is set (" + emulatorHost + "), so user changes"
                    + " would go to the emulator. Unset it outside the dev and test profiles.");
            }
            if (credentials == null && emulatorHost == null && fake == null) {
                throw new IllegalStateException("FirebaseAuth acts as the project's service account and needs credentials:"
                    + " set FIREBASE_CREDENTIALS to a service account key, or run on Google Cloud.");
            }
            return new FirebaseAuth(this);
        }
    }
}
