package dev.blackmarlin.firebase;

import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.security.JwtAlgorithm;
import dev.blackmarlin.security.JwtAuthenticator;
import java.net.http.HttpClient;
import java.security.PublicKey;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Signs callers in with Firebase Authentication: an {@code Authorization: Bearer <ID token>}
 * header from the Firebase client SDK's {@code getIdToken()}, or a Firebase session cookie.
 *
 * <pre>{@code
 * @Provides
 * static FirebaseAuthenticator firebase(Config config) {
 *     return FirebaseAuthenticator.builder().fromConfig(config).build();
 * }
 * }</pre>
 *
 * <p>A token is accepted when it's signed with one of Google's keys (fetched, cached and rotated),
 * {@code iss} is {@code https://securetoken.google.com/<project-id>}, {@code aud} is the project
 * id, it hasn't expired, {@code iat} and {@code auth_time} aren't in the future, and {@code sub}
 * names the user. The caller's subject is the Firebase uid, and {@link FirebaseUser#of} reads the
 * email and sign-in provider. Roles and permissions come from custom claims, {@code roles} and
 * {@code permissions} unless configured otherwise.
 *
 * <p>Bearer tokens from other issuers are left to the app's other authenticators, so a
 * {@link JwtAuthenticator} for the app's own tokens can sit after this one. No credentials are
 * needed: verifying uses Google's public keys only.
 */
public final class FirebaseAuthenticator implements Authenticator {

    static final String ID_TOKEN_KEYS = "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com";
    static final String SESSION_COOKIE_KEYS = "https://www.googleapis.com/identitytoolkit/v3/relyingparty/publicKeys";

    private final String projectId;
    private final String idIssuer;
    private final String sessionIssuer;
    private final JwtAuthenticator idTokens;
    private final JwtAuthenticator sessionCookies;
    private final String cookieName;
    private final String emulatorHost;
    private final List<String> rolesClaims;
    private final List<String> permissionsClaims;
    private final long leewaySeconds;
    private final Clock clock;
    private final AccountLink link;
    private final FirebaseUsers revocations;
    private final java.time.Duration revocationsCache;
    final FirebaseActivity activity;

    private FirebaseAuthenticator(Builder b) {
        this.projectId = b.projectId;
        this.idIssuer = "https://securetoken.google.com/" + b.projectId;
        this.sessionIssuer = "https://session.firebase.google.com/" + b.projectId;
        this.cookieName = b.cookieName;
        this.emulatorHost = b.emulatorHost;
        this.rolesClaims = b.rolesClaims;
        this.permissionsClaims = b.permissionsClaims;
        this.leewaySeconds = b.leewaySeconds;
        this.clock = b.clock;
        this.link = b.link;
        this.revocations = b.revocations;
        this.revocationsCache = b.revocationsCache;
        this.activity = new FirebaseActivity(b.clock);
        this.idTokens = verifier(b, idIssuer, ID_TOKEN_KEYS, "Firebase ID token");
        this.sessionCookies = b.cookieName == null ? null : verifier(b, sessionIssuer, SESSION_COOKIE_KEYS,
            "Firebase session cookie");
    }

    private static JwtAuthenticator verifier(Builder b, String issuer, String keys, String name) {
        JwtAuthenticator.Builder jwt = JwtAuthenticator.builder().issuer(issuer).audience(b.projectId)
            .algorithms(JwtAlgorithm.RS256).leewaySeconds(b.leewaySeconds).clock(b.clock).describedAs(name);
        if (b.publicKey != null) {
            jwt.publicKey(b.publicKey);
        } else {
            jwt.jwksUri(keys);
        }
        if (b.http != null) {
            jwt.httpClient(b.http);
        }
        return jwt.build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The Firebase project whose users this signs in. */
    public String projectId() {
        return projectId;
    }

    /** Whether tokens from the Auth emulator are accepted, in dev and test only. */
    public boolean emulator() {
        return emulatorHost != null;
    }

    /** Whether each sign-in also asks Firebase whether the user was disabled or their tokens revoked. */
    public boolean checksRevoked() {
        return revocations != null;
    }

    /** The session cookie's name, or null when session cookies aren't accepted. */
    public String sessionCookie() {
        return cookieName;
    }

    @Override
    public Optional<Principal> authenticate(Context ctx) {
        Optional<String> header = ctx.header("Authorization");
        if (header.isPresent() && header.get().regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = header.get().substring(7).trim();
            if (Claims.part(token, 1).map(c -> !idIssuer.equals(c.get("iss"))).orElse(false)) {
                return Optional.empty();                       // another issuer's token, for the next authenticator
            }
            return Optional.of(signIn(token, "id-token"));
        }
        if (cookieName != null) {
            Optional<String> cookie = ctx.cookie(cookieName).filter(v -> !v.isBlank());
            if (cookie.isPresent()) {
                return Optional.of(signIn(cookie.get(), "session-cookie"));
            }
        }
        return Optional.empty();
    }

    private Principal signIn(String token, String kind) {
        try {
            Map<String, Object> claims = verify(token, kind);
            Principal principal = new Principal(claims.get("sub").toString(), Claims.names(claims, rolesClaims),
                Claims.names(claims, permissionsClaims), claims);
            if (link != null) {
                principal = link.principal(principal, clock.instant());
            }
            activity.ok(kind, claims.get("sub").toString());
            return principal;
        } catch (HttpStatusException e) {
            activity.failed(kind, e.getMessage());
            throw e;
        }
    }

    /**
     * Checks a Firebase ID token as {@link #authenticate} does and returns its claims, such as for
     * a sign-in route that receives the token in its body.
     *
     * @throws HttpStatusException 401 saying what's wrong with the token
     */
    public Map<String, Object> verifyIdToken(String token) {
        return verify(token, "id-token");
    }

    /**
     * Checks a session cookie's value as {@link #authenticate} does and returns its claims.
     *
     * @throws HttpStatusException 401 saying what's wrong with the cookie
     */
    public Map<String, Object> verifySessionCookie(String cookie) {
        if (sessionCookies == null) {
            throw new IllegalStateException("Session cookies aren't on: set marlin.firebase.auth.session-cookie to the"
                + " cookie's name, such as __session.");
        }
        return verify(cookie, "session-cookie");
    }

    private Map<String, Object> verify(String token, String kind) {
        boolean cookie = kind.equals("session-cookie");
        Map<String, Object> claims = emulatorHost != null && !cookie && unsigned(token)
            ? emulatorClaims(token)
            : (cookie ? sessionCookies : idTokens).verify(token);
        long now = clock.instant().getEpochSecond();
        String name = cookie ? "Firebase session cookie" : "Firebase ID token";
        Long iat = Claims.seconds(claims, "iat");
        if (iat == null || iat > now + leewaySeconds) {
            throw HttpStatusException.unauthorized("Invalid " + name + ": " + (iat == null ? "it has no iat claim"
                : "it was issued in the future (iat). Check the server's clock") + ".");
        }
        Long authTime = Claims.seconds(claims, "auth_time");
        if (authTime == null || authTime > now + leewaySeconds) {
            throw HttpStatusException.unauthorized("Invalid " + name + ": " + (authTime == null ? "it has no auth_time claim"
                : "its sign-in time (auth_time) is in the future. Check the server's clock") + ".");
        }
        if (revocations != null) {
            checkRevoked(claims.get("sub").toString(), authTime, name);
        }
        return claims;
    }

    /** {@code check-revoked}: the user still exists, isn't disabled, and hasn't had their tokens revoked since. */
    private void checkRevoked(String uid, long authTime, String name) {
        FirebaseUsers.Status status = revocations.status(uid, revocationsCache);
        if (!status.exists()) {
            throw HttpStatusException.unauthorized("This " + name + " is for a Firebase user who was deleted.");
        }
        if (status.disabled()) {
            throw HttpStatusException.unauthorized("This Firebase user is disabled, so their " + name + " isn't accepted."
                + " Enable them in the Firebase console or with users().enable(uid).");
        }
        if (status.tokensValidAfter() != null && authTime < status.tokensValidAfter().getEpochSecond()) {
            throw HttpStatusException.unauthorized("This " + name + " was revoked: the user's sessions were ended after"
                + " they signed in. Sign in again.");
        }
    }

    private static boolean unsigned(String token) {
        return Claims.part(token, 0).map(h -> "none".equals(h.get("alg"))).orElse(false);
    }

    /** The Auth emulator's tokens aren't signed: the claims are checked, not the signature. */
    private Map<String, Object> emulatorClaims(String token) {
        Map<String, Object> claims = Claims.part(token, 1).orElseThrow(() -> HttpStatusException.unauthorized(
            "Invalid Firebase ID token: it isn't a JWT (header.payload.signature)."));
        long now = clock.instant().getEpochSecond();
        Long exp = Claims.seconds(claims, "exp");
        String why = exp == null ? "the token has no exp claim"
            : now > exp + leewaySeconds ? "the token expired"
            : !idIssuer.equals(claims.get("iss")) ? "the token's issuer isn't " + idIssuer
            : !projectId.equals(claims.get("aud")) ? "the token isn't for project " + projectId
            : claims.get("sub") == null || claims.get("sub").toString().isBlank() ? "the token has no sub claim naming the caller"
            : null;
        if (why != null) {
            throw HttpStatusException.unauthorized("Invalid Firebase ID token from the Auth emulator: " + why + ".");
        }
        return claims;
    }

    @Override
    public String challenge() {
        return "Bearer";
    }

    @Override
    public String hint() {
        return "send an Authorization: Bearer <Firebase ID token> header"
            + (cookieName == null ? "" : ", or the " + cookieName + " session cookie");
    }

    @Override
    public Map<String, Map<String, Object>> openApiSchemes() {
        return Map.of("bearerAuth", Map.of("type", "http", "scheme", "bearer", "bearerFormat", "JWT"));
    }

    /**
     * Links a Firebase user to an account the caller already signed in to, so the Firebase sign-in
     * reaches that account from then on. Only with {@link Builder#linkAccounts}.
     *
     * @throws HttpStatusException 401 for an invalid token, 409 when the Firebase user is linked already
     */
    public void link(String accountId, String idToken) {
        if (link == null) {
            throw new IllegalStateException("FirebaseAuthenticator links accounts only with linkAccounts(accounts, identities)"
                + " on its builder.");
        }
        link.link(accountId, verifyIdToken(idToken), clock.instant());
    }

    public static final class Builder {
        private String projectId;
        private String cookieName;
        private String emulatorHost;
        private boolean devOrTest;
        private List<String> rolesClaims = List.of("roles");
        private List<String> permissionsClaims = List.of("permissions");
        private long leewaySeconds = 30;
        private Clock clock = Clock.systemUTC();
        private PublicKey publicKey;
        private HttpClient http;
        private AccountLink link;
        private FirebaseUsers revocations;
        private java.time.Duration revocationsCache = java.time.Duration.ofMinutes(1);
        private Config config;
        private FirebaseUsers users;

        private Builder() {
        }

        /** The Firebase project id, as in the Firebase console's project settings. */
        public Builder projectId(String projectId) {
            this.projectId = projectId;
            return this;
        }

        /**
         * Also accept Firebase session cookies by this name, for server-rendered pages. Firebase
         * Hosting passes only the cookie named {@code __session} to the backend.
         */
        public Builder sessionCookie(String name) {
            this.cookieName = name;
            return this;
        }

        /** The custom claims with the caller's roles, merged. Default {@code roles}. */
        public Builder rolesClaim(String... claims) {
            this.rolesClaims = List.of(claims);
            return this;
        }

        /** The custom claims with the caller's permissions, merged. Default {@code permissions}. */
        public Builder permissionsClaim(String... claims) {
            this.permissionsClaims = List.of(claims);
            return this;
        }

        /** Clock skew allowed on {@code exp}, {@code iat} and {@code auth_time}. Default 30 seconds. */
        public Builder leewaySeconds(long seconds) {
            this.leewaySeconds = seconds;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** Verify with this RSA key instead of Google's, as {@link FakeFirebase} does in tests. */
        public Builder publicKey(PublicKey key) {
            this.publicKey = key;
            return this;
        }

        /** The HTTP client that fetches Google's keys. */
        public Builder httpClient(HttpClient client) {
            this.http = client;
            return this;
        }

        /**
         * On each sign-in, find the account linked to the Firebase user, or create one without a
         * password for a verified email that has no account yet. The caller is then the account:
         * its id is the subject and its roles apply. The link is kept as marlin-oauth2's identity
         * with provider {@code firebase}.
         */
        public Builder linkAccounts(dev.blackmarlin.accounts.Accounts accounts,
                                    dev.blackmarlin.oauth2.ExternalIdentityStore identities) {
            this.link = new AccountLink(accounts, identities);
            return this;
        }

        /**
         * Also asks Firebase whether the user was deleted or disabled or their tokens revoked,
         * remembering the answer for {@code cacheFor}. Changes made through these
         * {@link FirebaseUsers} apply at once; changes elsewhere, such as in the Firebase console,
         * within {@code cacheFor}. Each sign-in may then call Google, so it needs credentials.
         */
        public Builder checkRevoked(FirebaseUsers users, java.time.Duration cacheFor) {
            this.revocations = users;
            this.revocationsCache = cacheFor;
            return this;
        }

        /**
         * The users {@code marlin.firebase.auth.check-revoked} asks, when it's on: the app's own
         * {@code firebaseAuth.users()}, so its changes apply at once. Without it, check-revoked makes
         * its own from config.
         */
        public Builder users(FirebaseUsers users) {
            this.users = users;
            return this;
        }

        /** {@link #checkRevoked(FirebaseUsers, java.time.Duration)}, remembering answers for a minute. */
        public Builder checkRevoked(FirebaseUsers users) {
            return checkRevoked(users, java.time.Duration.ofMinutes(1));
        }

        /**
         * Reads {@code marlin.firebase.project-id}, {@code .auth.session-cookie},
         * {@code .auth.roles-claim} and {@code .auth.permissions-claim} (names separated by commas),
         * {@code .auth-emulator-host}, which is set from {@code FIREBASE_AUTH_EMULATOR_HOST}, and
         * {@code .auth.check-revoked} (true or false), which calls Firebase with the credentials.
         */
        public Builder fromConfig(Config config) {
            config.get("marlin.firebase.project-id").filter(v -> !v.isBlank()).ifPresent(this::projectId);
            config.get("marlin.firebase.auth.session-cookie").filter(v -> !v.isBlank()).ifPresent(this::sessionCookie);
            config.get("marlin.firebase.auth.roles-claim").filter(v -> !v.isBlank())
                .ifPresent(v -> rolesClaim(split(v)));
            config.get("marlin.firebase.auth.permissions-claim").filter(v -> !v.isBlank())
                .ifPresent(v -> permissionsClaim(split(v)));
            config.get("marlin.firebase.auth-emulator-host").filter(v -> !v.isBlank()).ifPresent(v -> emulatorHost = v);
            devOrTest = config.hasProfile("dev") || config.hasProfile("test");
            if (config.get("marlin.firebase.auth.check-revoked").map(v -> v.trim().equals("true")).orElse(false)) {
                this.config = config;
            }
            return this;
        }

        /** Accept unsigned tokens from the Auth emulator at this host, such as {@code localhost:9099}. Dev and test only. */
        public Builder emulator(String host) {
            this.emulatorHost = host;
            this.devOrTest = true;
            return this;
        }

        private static String[] split(String names) {
            return java.util.Arrays.stream(names.split(",")).map(String::trim).filter(n -> !n.isEmpty())
                .toArray(String[]::new);
        }

        public FirebaseAuthenticator build() {
            if (projectId == null || projectId.isBlank()) {
                throw new IllegalStateException("FirebaseAuthenticator needs the Firebase project id: set"
                    + " marlin.firebase.project-id, as shown in the Firebase console's project settings.");
            }
            if (emulatorHost != null && !devOrTest) {
                throw new IllegalStateException("FIREBASE_AUTH_EMULATOR_HOST is set (" + emulatorHost + "), and the Auth"
                    + " emulator's tokens aren't signed, so anyone could sign in as anyone. Unset FIREBASE_AUTH_EMULATOR_HOST"
                    + " outside the dev and test profiles.");
            }
            if (rolesClaims.isEmpty() || permissionsClaims.isEmpty()) {
                throw new IllegalStateException("rolesClaim and permissionsClaim need a claim name, such as \"roles\".");
            }
            if (config != null && revocations == null) {
                revocations = users != null ? users : FirebaseAuth.builder().fromConfig(config).build().users();
            }
            return new FirebaseAuthenticator(this);
        }
    }
}
