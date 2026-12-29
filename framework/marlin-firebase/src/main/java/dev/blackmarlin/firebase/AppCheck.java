package dev.blackmarlin.firebase;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.security.JwtAlgorithm;
import dev.blackmarlin.security.JwtAuthenticator;
import java.net.http.HttpClient;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;

/**
 * Lets a request through only from the genuine app: it must carry a Firebase App Check token in
 * the {@code X-Firebase-AppCheck} header, which the client SDK gets through Play Integrity, App
 * Attest, DeviceCheck or reCAPTCHA. Put it on a controller or route with
 * {@code @UseGuards(AppCheck.class)}, and provide it:
 *
 * <pre>{@code
 * @Provides
 * static AppCheck appCheck(Config config) {
 *     return AppCheck.builder().fromConfig(config).build();
 * }
 * }</pre>
 *
 * <p>The token must be signed with App Check's keys (fetched, cached and rotated), with
 * {@code iss} {@code https://firebaseappcheck.googleapis.com/<project-number>} and {@code aud}
 * including {@code projects/<project-number>}. A missing or invalid token gets 401 before the
 * handler runs. {@link #app(Context)} names the app that sent it. For tokens that work once,
 * use {@link LimitedUseAppCheck}.
 */
public final class AppCheck implements Guard {

    /** The header the Firebase client SDKs send the token in. */
    public static final String HEADER = "X-Firebase-AppCheck";
    static final String KEYS = "https://firebaseappcheck.googleapis.com/v1/jwks";
    private static final String ATTRIBUTE = "marlin.firebase.app-check";

    private final String projectNumber;
    private final JwtAuthenticator tokens;
    final FirebaseActivity activity;

    private AppCheck(Builder b) {
        this.projectNumber = b.projectNumber;
        this.activity = new FirebaseActivity(b.clock);
        JwtAuthenticator.Builder jwt = JwtAuthenticator.builder()
            .issuer("https://firebaseappcheck.googleapis.com/" + b.projectNumber)
            .audience("projects/" + b.projectNumber).algorithms(JwtAlgorithm.RS256).clock(b.clock)
            .describedAs("App Check token");
        if (b.publicKey != null) {
            jwt.publicKey(b.publicKey);
        } else {
            jwt.jwksUri(KEYS);
        }
        if (b.http != null) {
            jwt.httpClient(b.http);
        }
        this.tokens = jwt.build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The Firebase project number App Check tokens are issued for. */
    public String projectNumber() {
        return projectNumber;
    }

    @Override
    public boolean canActivate(Context ctx) {
        verify(ctx);
        return true;
    }

    /**
     * Checks the request's App Check token and returns its claims; {@code sub} is the app id.
     *
     * @throws HttpStatusException 401 when the token is missing or invalid
     */
    Map<String, Object> verify(Context ctx) {
        String token = token(ctx);
        try {
            Map<String, Object> claims = tokens.verify(token);
            ctx.attribute(ATTRIBUTE, claims.get("sub").toString());
            activity.ok("app-check", claims.get("sub").toString());
            return claims;
        } catch (HttpStatusException e) {
            activity.failed("app-check", e.getMessage());
            throw e;
        }
    }

    static String token(Context ctx) {
        return ctx.header(HEADER).filter(v -> !v.isBlank()).orElseThrow(() -> HttpStatusException.unauthorized(
            "This route needs an App Check token. Send the " + HEADER + " header with a token from Firebase App Check's"
                + " getToken() in the client."));
    }

    /** The id of the app whose App Check token this request carried, once {@link AppCheck} let it through. */
    public static Optional<String> app(Context ctx) {
        return Optional.ofNullable(ctx.attribute(ATTRIBUTE));
    }

    public static final class Builder {
        private String projectNumber;
        private Clock clock = Clock.systemUTC();
        private PublicKey publicKey;
        private HttpClient http;

        private Builder() {
        }

        /** The Firebase project number, as in the Firebase console's project settings. */
        public Builder projectNumber(String number) {
            this.projectNumber = number;
            return this;
        }

        /** Reads {@code marlin.firebase.project-number}. */
        public Builder fromConfig(Config config) {
            config.get("marlin.firebase.project-number").filter(v -> !v.isBlank()).ifPresent(this::projectNumber);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** Verify with this RSA key instead of App Check's, as {@link FakeFirebase} does in tests. */
        public Builder publicKey(PublicKey key) {
            this.publicKey = key;
            return this;
        }

        /** The HTTP client that fetches App Check's keys. */
        public Builder httpClient(HttpClient client) {
            this.http = client;
            return this;
        }

        public AppCheck build() {
            if (projectNumber == null || !projectNumber.matches("\\d+")) {
                throw new IllegalStateException("AppCheck needs the Firebase project number"
                    + (projectNumber == null ? "" : ", digits only, and it's " + projectNumber)
                    + ": set marlin.firebase.project-number, as shown in the Firebase console's project settings.");
            }
            return new AppCheck(this);
        }
    }
}
