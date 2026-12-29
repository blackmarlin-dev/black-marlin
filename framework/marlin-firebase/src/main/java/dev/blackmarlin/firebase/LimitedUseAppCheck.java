package dev.blackmarlin.firebase;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * {@link AppCheck}, and the token works once: it's spent at Firebase, so a captured token can't
 * be sent again. For sensitive actions such as payments, with {@code @UseGuards(LimitedUseAppCheck.class)}.
 * The client sends a token from {@code getLimitedUseToken()}.
 *
 * <pre>{@code
 * @Provides
 * static LimitedUseAppCheck limitedUse(AppCheck appCheck, Config config) {
 *     return LimitedUseAppCheck.builder(appCheck).fromConfig(config).build();
 * }
 * }</pre>
 *
 * <p>Spending a token calls Firebase, so it needs credentials ({@link FirebaseCredentials}) and
 * the project id.
 */
public final class LimitedUseAppCheck implements Guard {

    static final String API = "https://firebaseappcheck.googleapis.com";

    private final AppCheck appCheck;
    private final FirebaseCredentials credentials;
    private final URI verify;
    private final HttpClient http;

    private LimitedUseAppCheck(Builder b) {
        this.appCheck = b.appCheck;
        this.credentials = b.credentials;
        this.verify = URI.create(b.api + "/v1beta/projects/" + b.projectId + ":verifyAppCheckToken");
        this.http = b.http != null ? b.http : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public static Builder builder(AppCheck appCheck) {
        return new Builder(appCheck);
    }

    @Override
    public boolean canActivate(Context ctx) {
        appCheck.verify(ctx);
        String token = AppCheck.token(ctx);
        HttpRequest request = HttpRequest.newBuilder(verify).timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer " + credentials.accessToken()).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("app_check_token", token)))).build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw unavailable(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("interrupted");
        }
        if (response.statusCode() != 200) {
            throw unavailable("it answered " + response.statusCode());
        }
        if (Json.parse(response.body()) instanceof Map<?, ?> body && Boolean.TRUE.equals(body.get("alreadyConsumed"))) {
            appCheck.activity.failed("app-check", "the limited-use token was already spent");
            throw HttpStatusException.unauthorized("This App Check token was already used, and this route takes each"
                + " limited-use token once. Get a new one with getLimitedUseToken() and send the request again.");
        }
        return true;
    }

    private static HttpStatusException unavailable(String why) {
        return new HttpStatusException(503, "Can't spend the App Check token at Firebase (" + why + "). Try again shortly.");
    }

    public static final class Builder {
        private final AppCheck appCheck;
        private FirebaseCredentials credentials;
        private String projectId;
        private String api = API;
        private HttpClient http;

        private Builder(AppCheck appCheck) {
            this.appCheck = appCheck;
        }

        public Builder credentials(FirebaseCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        public Builder projectId(String projectId) {
            this.projectId = projectId;
            return this;
        }

        /** Reads {@code marlin.firebase.project-id} and the credentials, as {@link FirebaseCredentials#fromConfig}. */
        public Builder fromConfig(Config config) {
            config.get("marlin.firebase.project-id").filter(v -> !v.isBlank()).ifPresent(this::projectId);
            credentials = FirebaseCredentials.fromConfig(config);
            return this;
        }

        /** Where App Check's API is, for tests. Default {@code https://firebaseappcheck.googleapis.com}. */
        public Builder api(String base) {
            this.api = base;
            return this;
        }

        public Builder httpClient(HttpClient client) {
            this.http = client;
            return this;
        }

        public LimitedUseAppCheck build() {
            if (projectId == null || projectId.isBlank()) {
                throw new IllegalStateException("LimitedUseAppCheck needs the Firebase project id: set"
                    + " marlin.firebase.project-id.");
            }
            if (credentials == null) {
                throw new IllegalStateException("LimitedUseAppCheck spends tokens at Firebase and needs credentials: set"
                    + " FIREBASE_CREDENTIALS to a service account key, or run on Google Cloud.");
            }
            return new LimitedUseAppCheck(this);
        }
    }
}
