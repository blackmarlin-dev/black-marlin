package dev.blackmarlin.firebase;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.security.Jwt;
import dev.blackmarlin.security.JwtAlgorithm;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Access tokens for the Google APIs Firebase features call, such as spending a limited-use App
 * Check token or sending a push message. Verifying ID tokens and App Check tokens needs none.
 *
 * <p>From a service account key, the JSON file the Firebase console downloads (Project settings,
 * Service accounts), or on Google Cloud from the metadata server. A token is reused until a
 * minute before it expires.
 */
public final class FirebaseCredentials {

    static final String SCOPES = "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/firebase.messaging";
    static final String METADATA = "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/";
    static final String IAM = "https://iamcredentials.googleapis.com";

    private record Token(String value, Instant expiresAt) {
    }

    private final String clientEmail;
    private final String keyId;
    private final PrivateKey key;
    private final URI tokenUri;
    private final HttpClient http;
    private final Clock clock;
    private final String metadata;
    private final String iam;
    private Token token;
    private String metadataEmail;

    private FirebaseCredentials(String clientEmail, String keyId, PrivateKey key, URI tokenUri, HttpClient http, Clock clock,
                                String metadata, String iam) {
        this.clientEmail = clientEmail;
        this.keyId = keyId;
        this.key = key;
        this.tokenUri = tokenUri;
        this.http = http;
        this.clock = clock;
        this.metadata = metadata;
        this.iam = iam;
    }

    /**
     * From a service account key's JSON. Read it from config, never from a file in the repository:
     * {@code marlin.firebase.credentials: ${FIREBASE_CREDENTIALS:}}.
     */
    public static FirebaseCredentials serviceAccount(String json, HttpClient http, Clock clock) {
        Object parsed;
        try {
            parsed = Json.parse(json);
        } catch (RuntimeException e) {
            throw new IllegalStateException("The Firebase credentials aren't JSON. Set FIREBASE_CREDENTIALS to the service"
                + " account key file's contents, or to its path.");
        }
        if (!(parsed instanceof Map<?, ?> account) || !"service_account".equals(account.get("type"))
            || !(account.get("client_email") instanceof String email) || !(account.get("private_key") instanceof String pem)) {
            throw new IllegalStateException("The Firebase credentials aren't a service account key: they need type"
                + " service_account, client_email and private_key. Download a key in the Firebase console (Project"
                + " settings, Service accounts, Generate new private key).");
        }
        String uri = account.get("token_uri") instanceof String t ? t : "https://oauth2.googleapis.com/token";
        return new FirebaseCredentials(email, account.get("private_key_id") instanceof String id ? id : null, privateKey(pem),
            URI.create(uri), http, clock, METADATA, IAM);
    }

    /** From the Google Cloud metadata server, for apps running on Cloud Run, GKE or Compute Engine. */
    public static FirebaseCredentials metadataServer(HttpClient http, Clock clock) {
        return metadataServer(http, clock, METADATA, IAM);
    }

    /** For tests: a metadata server and IAM API at these addresses. */
    static FirebaseCredentials metadataServer(HttpClient http, Clock clock, String metadata, String iam) {
        return new FirebaseCredentials(null, null, null, URI.create(metadata + "token"), http, clock, metadata, iam);
    }

    /**
     * Reads {@code marlin.firebase.credentials}: a service account key's JSON, or the path to its
     * file. When it's empty, the metadata server's.
     */
    public static FirebaseCredentials fromConfig(Config config) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String value = config.get("marlin.firebase.credentials").map(String::trim).orElse("");
        if (value.isEmpty()) {
            return metadataServer(http, Clock.systemUTC());
        }
        if (!value.startsWith("{")) {
            try {
                value = Files.readString(Path.of(value));
            } catch (IOException e) {
                throw new IllegalStateException("marlin.firebase.credentials names a file that can't be read (" + e.getMessage()
                    + "). Set FIREBASE_CREDENTIALS to the service account key's contents or path.");
            }
        }
        return serviceAccount(value, http, Clock.systemUTC());
    }

    /** Whether these come from the metadata server rather than a key. */
    public boolean fromMetadataServer() {
        return key == null;
    }

    /** The service account's email, or null on the metadata server. */
    public String clientEmail() {
        return clientEmail;
    }

    /**
     * The service account's email: the key's, or on Google Cloud the one the metadata server
     * names.
     */
    synchronized String serviceAccountEmail() {
        if (key != null) {
            return clientEmail;
        }
        if (metadataEmail == null) {
            HttpResponse<String> answer = call(HttpRequest.newBuilder(URI.create(metadata + "email"))
                .header("Metadata-Flavor", "Google").timeout(Duration.ofSeconds(5)).GET().build(), "the metadata server");
            if (answer.statusCode() != 200) {
                throw unavailableFrom("the metadata server", "it answered " + answer.statusCode());
            }
            metadataEmail = answer.body().trim();
        }
        return metadataEmail;
    }

    /**
     * A JWT with these claims signed as the service account: with the key, or on Google Cloud
     * through the IAM Credentials API, which needs the Service Account Token Creator role on the
     * account itself.
     */
    String signJwt(Map<String, Object> claims) {
        if (key != null) {
            return Jwt.sign(claims, JwtAlgorithm.RS256, key, keyId);
        }
        String email = serviceAccountEmail();
        HttpRequest request = HttpRequest.newBuilder(URI.create(iam + "/v1/projects/-/serviceAccounts/"
                + URLEncoder.encode(email, StandardCharsets.UTF_8) + ":signJwt"))
            .header("Authorization", "Bearer " + accessToken()).header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("payload", Json.write(claims))))).build();
        HttpResponse<String> response = call(request, "Google's IAM Credentials API");
        if (response.statusCode() == 403) {
            throw new HttpStatusException(503, "Google refused to sign a token as " + email + ". Grant that service"
                + " account the Service Account Token Creator role on itself (IAM, Service accounts), or set"
                + " FIREBASE_CREDENTIALS to a key.");
        }
        if (response.statusCode() != 200) {
            throw unavailableFrom("Google's IAM Credentials API", "it answered " + response.statusCode());
        }
        if (!(Json.parse(response.body()) instanceof Map<?, ?> answer) || !(answer.get("signedJwt") instanceof String jwt)) {
            throw unavailableFrom("Google's IAM Credentials API", "its answer has no signedJwt");
        }
        return jwt;
    }

    private HttpResponse<String> call(HttpRequest request, String what) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw unavailableFrom(what, "it can't be reached (" + e.getMessage() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailableFrom(what, "interrupted");
        }
    }

    private static HttpStatusException unavailableFrom(String what, String why) {
        return new HttpStatusException(503, "Can't sign as the Firebase service account: " + what + " failed, " + why + ".");
    }

    /**
     * An OAuth access token for Google's APIs.
     *
     * @throws HttpStatusException 503 when Google can't be reached or refuses the key
     */
    public synchronized String accessToken() {
        Instant now = clock.instant();
        if (token != null && now.isBefore(token.expiresAt().minusSeconds(60))) {
            return token.value();
        }
        HttpRequest request = key == null
            ? HttpRequest.newBuilder(tokenUri).header("Metadata-Flavor", "Google")
                .timeout(Duration.ofSeconds(5)).GET().build()
            : HttpRequest.newBuilder(tokenUri).header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofString(
                    "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", StandardCharsets.UTF_8)
                        + "&assertion=" + assertion(now))).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw unavailable("it answered " + response.statusCode()
                    + (key == null ? "" : ". Check that the service account key wasn't deleted"));
            }
            Map<?, ?> body = (Map<?, ?>) Json.parse(response.body());
            if (!(body.get("access_token") instanceof String value) || !(body.get("expires_in") instanceof Number ttl)) {
                throw unavailable("its answer has no access_token");
            }
            token = new Token(value, now.plusSeconds(ttl.longValue()));
            return value;
        } catch (IOException e) {
            throw unavailable(key == null ? "the metadata server can't be reached outside Google Cloud. Set"
                + " FIREBASE_CREDENTIALS to a service account key" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("interrupted");
        }
    }

    private String assertion(Instant now) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", clientEmail);
        claims.put("scope", SCOPES);
        claims.put("aud", tokenUri.toString());
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.getEpochSecond() + 3600);
        return Jwt.sign(claims, JwtAlgorithm.RS256, key, keyId);
    }

    private HttpStatusException unavailable(String why) {
        return new HttpStatusException(503, "Can't get a Google access token from " + tokenUri + ": " + why + ".");
    }

    private static PrivateKey privateKey(String pem) {
        String body = pem.replaceAll("-----(BEGIN|END) PRIVATE KEY-----", "").replaceAll("\\s", "");
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("The service account's private_key isn't an RSA key in PKCS#8 PEM form."
                + " Download a new key in the Firebase console.");
        }
    }
}
