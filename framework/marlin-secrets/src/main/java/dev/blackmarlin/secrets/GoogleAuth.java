package dev.blackmarlin.secrets;

import dev.blackmarlin.core.config.ConfigException;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Google access tokens, from Application Default Credentials: a key file
 * ({@code GOOGLE_APPLICATION_CREDENTIALS}, or gcloud's {@code application_default_credentials.json}),
 * else the metadata server, as GKE Workload Identity, Cloud Run and Compute Engine provide.
 * Tokens are refreshed five minutes before they expire.
 */
final class GoogleAuth {

    static final String SCOPE = "https://www.googleapis.com/auth/cloud-platform";
    private static final String METADATA = "http://metadata.google.internal";

    private final Function<String, Optional<String>> env;
    private final Http http;
    private final Clock clock;
    private Credentials credentials;
    private String token;
    private Instant renewAt = Instant.MIN;

    /** Where tokens come from, picked on first use. */
    private sealed interface Credentials {
    }

    private record ServiceAccount(String email, PrivateKey key, String tokenUri, Optional<String> project) implements Credentials {
    }

    private record AuthorizedUser(String clientId, String clientSecret, String refreshToken, Optional<String> project)
        implements Credentials {
    }

    private record Metadata(String base) implements Credentials {
    }

    GoogleAuth(Function<String, Optional<String>> env, Http http, Clock clock) {
        this.env = env;
        this.http = http;
        this.clock = clock;
    }

    /** A token for {@code Authorization: Bearer}. */
    synchronized String token() {
        if (token != null && clock.instant().isBefore(renewAt)) {
            return token;
        }
        Credentials source = credentials();
        Http.Response response = switch (source) {
            case ServiceAccount account -> http.post(account.tokenUri(), Map.of(), "application/x-www-form-urlencoded",
                "grant_type=" + form("urn:ietf:params:oauth:grant-type:jwt-bearer") + "&assertion=" + jwt(account));
            case AuthorizedUser user -> http.post("https://oauth2.googleapis.com/token", Map.of(),
                "application/x-www-form-urlencoded", "grant_type=refresh_token&client_id=" + form(user.clientId())
                    + "&client_secret=" + form(user.clientSecret()) + "&refresh_token=" + form(user.refreshToken()));
            case Metadata metadata -> metadataToken(metadata);
        };
        if (response.status() != 200) {
            throw new ConfigException("Google refused to issue an access token (" + response.status() + ": "
                + Http.error(response) + "). " + switch (source) {
                    case ServiceAccount account -> "Check the key of " + account.email() + " hasn't been deleted or disabled.";
                    case AuthorizedUser user -> "Run `gcloud auth application-default login` again.";
                    case Metadata metadata -> "Check the workload's service account (Workload Identity on GKE).";
                });
        }
        JsonNode json = Http.json(response);
        token = json.path("access_token").asString();
        long expires = json.path("expires_in").asLong(3600);
        renewAt = clock.instant().plusSeconds(Math.max(expires - 300, expires / 2));
        return token;
    }

    private Http.Response metadataToken(Metadata metadata) {
        try {
            return http.get(metadata.base() + "/computeMetadata/v1/instance/service-accounts/default/token",
                Map.of("Metadata-Flavor", "Google"));
        } catch (ConfigException e) {
            throw new ConfigException("There are no Google credentials: GOOGLE_APPLICATION_CREDENTIALS isn't set, gcloud has no"
                + " application-default login, and there's no metadata server at " + metadata.base() + ". Set"
                + " GOOGLE_APPLICATION_CREDENTIALS to a service account key, run `gcloud auth application-default login`,"
                + " or run on GKE (Workload Identity), Cloud Run or Compute Engine.", e);
        }
    }

    /** The project the credentials belong to, when they say. */
    synchronized Optional<String> project() {
        return switch (credentials()) {
            case ServiceAccount account -> account.project();
            case AuthorizedUser user -> user.project();
            case Metadata metadata -> {
                Http.Response response = http.get(metadata.base() + "/computeMetadata/v1/project/project-id",
                    Map.of("Metadata-Flavor", "Google"));
                yield response.status() == 200 ? Optional.of(response.body().strip()) : Optional.empty();
            }
        };
    }

    private Credentials credentials() {
        if (credentials == null) {
            credentials = pick();
        }
        return credentials;
    }

    private Credentials pick() {
        Optional<Path> file = env.apply("GOOGLE_APPLICATION_CREDENTIALS").map(Path::of);
        if (file.isEmpty()) {
            Path gcloud = env.apply("CLOUDSDK_CONFIG").map(Path::of)
                .orElseGet(() -> Path.of(System.getProperty("user.home"), ".config", "gcloud"))
                .resolve("application_default_credentials.json");
            file = Files.isRegularFile(gcloud) ? Optional.of(gcloud) : Optional.empty();
        }
        if (file.isPresent()) {
            return fromFile(file.get());
        }
        String host = env.apply("GCE_METADATA_HOST").map(h -> h.contains("://") ? h : "http://" + h).orElse(METADATA);
        return new Metadata(host.replaceAll("/+$", ""));
    }

    private static Credentials fromFile(Path file) {
        JsonNode json;
        try {
            json = Http.JSON.readTree(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            throw new ConfigException("Cannot read the Google credentials " + file + ": " + e.getMessage()
                + ". Point GOOGLE_APPLICATION_CREDENTIALS at a service account key (JSON).", e);
        }
        Optional<String> project = Optional.of(json.path("project_id").asString("")).filter(p -> !p.isEmpty())
            .or(() -> Optional.of(json.path("quota_project_id").asString("")).filter(p -> !p.isEmpty()));
        return switch (json.path("type").asString("")) {
            case "service_account" -> new ServiceAccount(json.path("client_email").asString(), privateKey(json, file),
                json.path("token_uri").asString("https://oauth2.googleapis.com/token"), project);
            case "authorized_user" -> new AuthorizedUser(json.path("client_id").asString(),
                json.path("client_secret").asString(), json.path("refresh_token").asString(), project);
            default -> throw new ConfigException("The Google credentials " + file + " are of type '" + json.path("type")
                .asString("") + "', which marlin-secrets can't use. Use a service account key, `gcloud auth"
                + " application-default login`, or the metadata server (Workload Identity on GKE, Cloud Run).");
        };
    }

    private static PrivateKey privateKey(JsonNode json, Path file) {
        try {
            String pem = json.path("private_key").asString().replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        } catch (Exception e) {
            throw new ConfigException("The service account key in " + file + " has no RSA private key it can read. Download"
                + " a new JSON key for the service account.", e);
        }
    }

    /** A signed assertion that the token endpoint swaps for an access token. */
    private String jwt(ServiceAccount account) {
        long now = clock.instant().getEpochSecond();
        Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
        String header = base64.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String claims = base64.encodeToString(Http.JSON.writeValueAsString(Map.of("iss", account.email(), "scope", SCOPE,
            "aud", account.tokenUri(), "iat", now, "exp", now + 3600)).getBytes(StandardCharsets.UTF_8));
        try {
            Signature rsa = Signature.getInstance("SHA256withRSA");
            rsa.initSign(account.key());
            rsa.update((header + "." + claims).getBytes(StandardCharsets.US_ASCII));
            return header + "." + claims + "." + base64.encodeToString(rsa.sign());
        } catch (java.security.GeneralSecurityException e) {
            throw new ConfigException("Cannot sign with the key of " + account.email() + ": " + e.getMessage()
                + ". Download a new JSON key for the service account.", e);
        }
    }

    private static String form(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
