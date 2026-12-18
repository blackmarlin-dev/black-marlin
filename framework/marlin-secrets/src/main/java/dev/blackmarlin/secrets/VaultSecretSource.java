package dev.blackmarlin.secrets;

import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.SecretSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;

/**
 * Reads secrets from HashiCorp Vault or OpenBao, from KV version 2 secrets. Active when
 * {@code marlin.secrets.vault.address} (or {@code VAULT_ADDR}) is set:
 * <pre>
 * marlin.secrets.vault:
 *   address: https://vault.internal:8200
 *   paths: [payments, shared]      # read from the "secret" mount; mount: changes it
 *   kubernetes-role: payments      # or VAULT_TOKEN
 *   poll: 5m
 * </pre>
 * A field named like a key ({@code payments.api-key}) sets it; any other name is matched like an
 * environment variable ({@code DB_PASSWORD}). Later paths win.
 */
public final class VaultSecretSource implements SecretSource {

    private static final String SA_TOKEN = "/var/run/secrets/kubernetes.io/serviceaccount/token";

    // Kubernetes logins, kept across reloads until two thirds of the token's lease has passed.
    private static final Map<String, Login> LOGINS = new ConcurrentHashMap<>();

    private record Login(String token, Instant renewAt) {
    }

    @Override
    public void load(Context context, Sink sink) {
        Optional<String> address = address(context);
        if (address.isEmpty()) {
            return;
        }
        String base = address.get().strip().replaceAll("/+$", "");
        Settings settings = settings(context, base);
        Stores.poll(context, "marlin.secrets.vault.poll");
        String token = token(context, settings, false);
        for (String path : settings.paths()) {
            String url = base + "/v1/" + settings.mount() + "/data/" + path;
            Http.Response response = settings.http().get(url, headers(settings, token));
            if (response.status() == 403 && settings.role().isPresent()) {
                // A cached login revoked early: log in again once.
                token = token(context, settings, true);
                response = settings.http().get(url, headers(settings, token));
            }
            JsonNode data = read(response, settings, path).path("data").path("data");
            for (Map.Entry<String, JsonNode> field : data.properties()) {
                Stores.set(sink, field.getKey(), field.getValue(), "vault " + settings.mount() + "/" + path);
            }
        }
    }

    @Override
    public Optional<Duration> poll(Context context) {
        if (address(context).isEmpty()) {
            return Optional.empty();
        }
        return Stores.poll(context, "marlin.secrets.vault.poll");
    }

    private static Optional<String> address(Context context) {
        return context.setting().apply("marlin.secrets.vault.address").or(() -> context.setting().apply("vault.addr"))
            .filter(a -> !a.isBlank());
    }

    private record Settings(String base, String mount, java.util.List<String> paths, Optional<String> namespace,
                            Optional<String> role, String authMount, Path jwtFile, Http http) {
    }

    private static Settings settings(Context context, String base) {
        java.util.List<String> paths = context.setting().apply("marlin.secrets.vault.paths").stream()
            .flatMap(p -> java.util.Arrays.stream(p.split(","))).map(String::strip).filter(p -> !p.isEmpty())
            .map(p -> p.replaceAll("^/+|/+$", "")).toList();
        if (paths.isEmpty()) {
            throw new ConfigException("marlin.secrets.vault.address is set, but marlin.secrets.vault.paths isn't. List the"
                + " KV secrets to read, such as `paths: [payments]` for `vault kv get -mount=secret payments`.");
        }
        String mount = context.setting().apply("marlin.secrets.vault.mount").map(m -> m.strip().replaceAll("^/+|/+$", ""))
            .orElse("secret");
        Optional<String> namespace = context.setting().apply("marlin.secrets.vault.namespace")
            .or(() -> context.setting().apply("vault.namespace")).filter(n -> !n.isBlank());
        Optional<String> role = context.setting().apply("marlin.secrets.vault.kubernetes-role").filter(r -> !r.isBlank());
        String authMount = context.setting().apply("marlin.secrets.vault.kubernetes-mount").orElse("kubernetes");
        Path jwtFile = Path.of(context.setting().apply("marlin.secrets.vault.kubernetes-token-file").orElse(SA_TOKEN));
        Http http = Http.withCa(context, "marlin.secrets.vault.ca-file");
        return new Settings(base, mount, paths, namespace, role, authMount, jwtFile, http);
    }

    private static Map<String, String> headers(Settings settings, String token) {
        return settings.namespace().isPresent()
            ? Map.of("X-Vault-Token", token, "X-Vault-Namespace", settings.namespace().get())
            : Map.of("X-Vault-Token", token);
    }

    private static String token(Context context, Settings settings, boolean fresh) {
        if (settings.role().isEmpty()) {
            return context.setting().apply("marlin.secrets.vault.token").or(() -> context.setting().apply("vault.token"))
                .filter(t -> !t.isBlank())
                .orElseThrow(() -> new ConfigException("Vault is set up at " + settings.base() + ", but there's no way to log"
                    + " in. Set VAULT_TOKEN, or marlin.secrets.vault.kubernetes-role to log in with the pod's service account."));
        }
        String cacheKey = settings.base() + "|" + settings.namespace().orElse("") + "|" + settings.authMount() + "|"
            + settings.role().get();
        Login cached = LOGINS.get(cacheKey);
        if (!fresh && cached != null && Instant.now().isBefore(cached.renewAt())) {
            return cached.token();
        }
        String jwt;
        try {
            jwt = Files.readString(settings.jwtFile()).strip();
        } catch (IOException e) {
            throw new ConfigException("Cannot read the service account token " + settings.jwtFile() + " to log in to Vault: "
                + e.getMessage() + ". Run in a pod with a service account token mounted, set"
                + " marlin.secrets.vault.kubernetes-token-file, or use VAULT_TOKEN.", e);
        }
        String body = Http.JSON.writeValueAsString(Map.of("role", settings.role().get(), "jwt", jwt));
        Map<String, String> headers = settings.namespace().isPresent()
            ? Map.of("X-Vault-Namespace", settings.namespace().get()) : Map.of();
        Http.Response response = settings.http().post(settings.base() + "/v1/auth/" + settings.authMount() + "/login",
            headers, "application/json", body);
        if (response.status() != 200) {
            throw new ConfigException("Vault refused the Kubernetes login for role " + settings.role().get() + " ("
                + response.status() + ": " + Http.error(response) + "). Check that the role exists at auth/"
                + settings.authMount() + " and is bound to this pod's service account and namespace.");
        }
        JsonNode auth = Http.json(response).path("auth");
        String token = auth.path("client_token").asString();
        long lease = Math.max(auth.path("lease_duration").asLong(), 60);
        LOGINS.put(cacheKey, new Login(token, Instant.now().plusSeconds(lease * 2 / 3)));
        return token;
    }

    private static JsonNode read(Http.Response response, Settings settings, String path) {
        String where = settings.mount() + "/" + path;
        return switch (response.status()) {
            case 200 -> Http.json(response);
            case 403 -> throw new ConfigException("Vault refused to read " + where + " (403). Give the token's policy"
                + " `read` on " + settings.mount() + "/data/" + path + ", or fix marlin.secrets.vault.paths.");
            case 404 -> throw new ConfigException("Vault has no secret at " + where + ". Create it with `vault kv put -mount="
                + settings.mount() + " " + path + " key=value`, or fix marlin.secrets.vault.paths and"
                + " marlin.secrets.vault.mount (KV version 2).");
            default -> throw new ConfigException("Vault answered " + response.status() + " for " + where + ": "
                + Http.error(response) + ". Check marlin.secrets.vault.address and that Vault is unsealed.");
        };
    }
}
