package dev.blackmarlin.secrets;

import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.SecretSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.zip.CRC32C;
import tools.jackson.databind.JsonNode;

/**
 * Reads secrets from Google Secret Manager. Active when {@code marlin.secrets.gcp.secrets} lists
 * some:
 * <pre>
 * marlin.secrets.gcp:
 *   project: my-project            # default GOOGLE_CLOUD_PROJECT, then the credentials' project
 *   secrets: [payments, db-password, webhook-secret@3]   # latest version unless @version
 *   poll: 5m
 * </pre>
 * A secret holding a JSON object sets one key per field; any other secret is matched like an
 * environment variable by its name ({@code db-password} sets {@code db.password}). Credentials are
 * Google's Application Default Credentials.
 */
public final class GcpSecretSource implements SecretSource {

    private static final String API = "https://secretmanager.googleapis.com";

    // One auth per set of Google variables, kept across reloads so tokens are reused.
    private static final Map<String, GoogleAuth> AUTHS = new ConcurrentHashMap<>();

    @Override
    public void load(Context context, Sink sink) {
        List<String> secrets = context.setting().apply("marlin.secrets.gcp.secrets").stream()
            .flatMap(s -> Arrays.stream(s.split(","))).map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (secrets.isEmpty()) {
            return;
        }
        Stores.poll(context, "marlin.secrets.gcp.poll");
        Function<String, Optional<String>> variables = name -> context.setting()
            .apply(name.toLowerCase(Locale.ROOT).replace('_', '.')).filter(v -> !v.isBlank());
        Http http = Http.standard();
        String authKey = String.join("\n", variables.apply("GOOGLE_APPLICATION_CREDENTIALS").orElse(""),
            variables.apply("CLOUDSDK_CONFIG").orElse(""), variables.apply("GCE_METADATA_HOST").orElse(""));
        GoogleAuth auth = AUTHS.computeIfAbsent(authKey, k -> new GoogleAuth(variables, http, Clock.systemUTC()));
        String token = auth.token();
        String project = context.setting().apply("marlin.secrets.gcp.project").or(() -> variables.apply("GOOGLE_CLOUD_PROJECT"))
            .filter(p -> !p.isBlank()).or(auth::project)
            .orElseThrow(() -> new ConfigException("marlin.secrets.gcp.secrets is set, but not the project they're in. Set"
                + " marlin.secrets.gcp.project or GOOGLE_CLOUD_PROJECT."));
        String base = context.setting().apply("marlin.secrets.gcp.endpoint").orElse(API).strip().replaceAll("/+$", "");
        for (String secret : secrets) {
            read(secret, project, base, token, http, sink);
        }
    }

    @Override
    public Optional<Duration> poll(Context context) {
        return context.setting().apply("marlin.secrets.gcp.secrets").filter(s -> !s.isBlank()).isEmpty()
            ? Optional.empty() : Stores.poll(context, "marlin.secrets.gcp.poll");
    }

    private static void read(String secret, String project, String base, String token, Http http, Sink sink) {
        int at = secret.indexOf('@');
        String name = at < 0 ? secret : secret.substring(0, at);
        String version = at < 0 ? "latest" : secret.substring(at + 1);
        String where = "projects/" + project + "/secrets/" + name + "/versions/" + version;
        Http.Response response = http.get(base + "/v1/" + where + ":access", Map.of("Authorization", "Bearer " + token));
        String detail = " (" + response.status() + ": " + Http.error(response) + ")";
        switch (response.status()) {
            case 200 -> { }
            case 403 -> throw new ConfigException("Google refused to read the secret " + name + " in " + project + detail
                + ". Give the app's service account roles/secretmanager.secretAccessor on it.");
            case 404 -> throw new ConfigException("Google Secret Manager has no " + (at < 0 ? "secret " + name
                : "version " + version + " of " + name) + " in project " + project + detail + ". Create it with `gcloud"
                + " secrets create " + name + " --project " + project + "`, or fix marlin.secrets.gcp.secrets.");
            default -> throw new ConfigException("Google Secret Manager answered " + response.status() + " for " + name
                + detail + ". Check marlin.secrets.gcp.project.");
        }
        JsonNode payload = Http.json(response).path("payload");
        byte[] data = Base64.getDecoder().decode(payload.path("data").asString(""));
        if (payload.has("dataCrc32c")) {
            CRC32C crc = new CRC32C();
            crc.update(data);
            if (crc.getValue() != Long.parseLong(payload.path("dataCrc32c").asString(payload.path("dataCrc32c").toString()))) {
                throw new ConfigException("The secret " + name + " arrived damaged (its checksum doesn't match). Restart"
                    + " to read it again; if it keeps happening, check the network path to Google.");
            }
        }
        String value = new String(data, StandardCharsets.UTF_8);
        String source = "gcp secret " + name;
        if (value.strip().startsWith("{")) {
            JsonNode object;
            try {
                object = Http.JSON.readTree(value);
            } catch (RuntimeException e) {
                throw new ConfigException("The secret " + name + " starts like a JSON object but isn't one. Add a version with"
                    + " valid JSON.", e);
            }
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                Stores.set(sink, field.getKey(), field.getValue(), source);
            }
        } else {
            sink.putVariable(name, value, source);
        }
    }
}
