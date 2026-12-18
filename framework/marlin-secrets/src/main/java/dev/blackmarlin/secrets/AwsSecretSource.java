package dev.blackmarlin.secrets;

import dev.blackmarlin.aws.AwsCredentialsProvider;
import dev.blackmarlin.aws.SigV4;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.SecretSource;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Reads secrets from AWS Secrets Manager. Active when {@code marlin.secrets.aws.secrets} lists
 * some:
 * <pre>
 * marlin.secrets.aws:
 *   secrets: [prod/payments, prod/webhook.secret]
 *   region: eu-west-1        # default AWS_REGION
 *   poll: 5m
 * </pre>
 * A secret holding a JSON object sets one key per field; any other secret sets the key named by
 * the last part of its name ({@code prod/webhook.secret} sets {@code webhook.secret}). Fields and
 * names without a dot are matched like environment variables ({@code DB_PASSWORD}). Credentials
 * come from the standard AWS chain: the pod's or instance's role, or {@code AWS_ACCESS_KEY_ID}.
 */
public final class AwsSecretSource implements SecretSource {

    private static final List<String> CHAIN_VARIABLES = List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY",
        "AWS_SESSION_TOKEN", "AWS_WEB_IDENTITY_TOKEN_FILE", "AWS_ROLE_ARN", "AWS_ROLE_SESSION_NAME", "AWS_REGION",
        "AWS_DEFAULT_REGION", "AWS_ENDPOINT_URL_STS", "AWS_SHARED_CREDENTIALS_FILE", "AWS_PROFILE",
        "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "AWS_CONTAINER_CREDENTIALS_FULL_URI", "AWS_CONTAINER_AUTHORIZATION_TOKEN",
        "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", "AWS_EC2_METADATA_DISABLED", "AWS_EC2_METADATA_SERVICE_ENDPOINT");

    // One chain per set of AWS variables, kept across reloads so temporary credentials are reused.
    private static final Map<String, AwsCredentialsProvider> CHAINS = new ConcurrentHashMap<>();

    @Override
    public void load(Context context, Sink sink) {
        List<String> ids = context.setting().apply("marlin.secrets.aws.secrets").stream()
            .flatMap(s -> Arrays.stream(s.split(","))).map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (ids.isEmpty()) {
            return;
        }
        // A typo in poll fails now, not after the store is read.
        Stores.poll(context, "marlin.secrets.aws.poll");
        Function<String, Optional<String>> variables = variables(context);
        String region = context.setting().apply("marlin.secrets.aws.region").or(() -> variables.apply("AWS_REGION"))
            .or(() -> variables.apply("AWS_DEFAULT_REGION")).map(String::strip).filter(r -> !r.isEmpty())
            .orElseThrow(() -> new ConfigException("marlin.secrets.aws.secrets is set, but there's no region to read them"
                + " from. Set marlin.secrets.aws.region or AWS_REGION, such as eu-west-1."));
        URI endpoint = URI.create(context.setting().apply("marlin.secrets.aws.endpoint")
            .or(() -> variables.apply("AWS_ENDPOINT_URL_SECRETS_MANAGER"))
            .orElse("https://secretsmanager." + region + ".amazonaws.com").strip().replaceAll("/+$", "") + "/");
        // Hashed, so the map doesn't hold the keys themselves.
        String key = SigV4.sha256Hex(CHAIN_VARIABLES.stream().map(v -> v + "=" + variables.apply(v).orElse(""))
            .reduce("", (a, b) -> a + "\n" + b).getBytes(StandardCharsets.UTF_8));
        SigV4 signer = new SigV4(CHAINS.computeIfAbsent(key, k -> AwsCredentialsProvider.standard(variables)), region,
            "secretsmanager");
        Http http = Http.standard();
        for (String id : ids) {
            read(id, region, endpoint, signer, http, sink);
        }
    }

    @Override
    public Optional<Duration> poll(Context context) {
        return context.setting().apply("marlin.secrets.aws.secrets").filter(s -> !s.isBlank()).isEmpty()
            ? Optional.empty() : Stores.poll(context, "marlin.secrets.aws.poll");
    }

    /** AWS variables from the environment, {@code .env} or flags, the way config reads them. */
    private static Function<String, Optional<String>> variables(Context context) {
        return name -> context.setting().apply(name.toLowerCase(Locale.ROOT).replace('_', '.')).filter(v -> !v.isBlank());
    }

    private static void read(String id, String region, URI endpoint, SigV4 signer, Http http, Sink sink) {
        String body = Http.JSON.writeValueAsString(Map.of("SecretId", id));
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/x-amz-json-1.1");
        headers.put("x-amz-target", "secretsmanager.GetSecretValue");
        Map<String, String> signed = new LinkedHashMap<>(Map.of("X-Amz-Target", "secretsmanager.GetSecretValue"));
        signed.putAll(signer.sign("POST", endpoint, headers, SigV4.sha256Hex(body.getBytes(StandardCharsets.UTF_8))));
        Http.Response response = http.post(endpoint.toString(), signed, "application/x-amz-json-1.1", body);
        if (response.status() != 200) {
            throw failure(id, region, response);
        }
        JsonNode secret = Http.json(response);
        if (!secret.path("SecretString").isString()) {
            throw new ConfigException("The AWS secret " + id + " holds binary data. Store it as text (SecretString), such as"
                + " a JSON object of keys, or base64 the value.");
        }
        String value = secret.path("SecretString").asString();
        String source = "aws secret " + id;
        if (value.strip().startsWith("{")) {
            JsonNode object;
            try {
                object = Http.JSON.readTree(value);
            } catch (RuntimeException e) {
                throw new ConfigException("The AWS secret " + id + " starts like a JSON object but isn't one. Fix its JSON,"
                    + " as the Secrets Manager console's key/value view writes it.", e);
            }
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                Stores.set(sink, field.getKey(), field.getValue(), source);
            }
        } else {
            String name = secret.path("Name").asString(id);
            Stores.set(sink, name.substring(name.lastIndexOf('/') + 1), value, source);
        }
    }

    private static ConfigException failure(String id, String region, Http.Response response) {
        String type = "";
        try {
            JsonNode error = Http.JSON.readTree(response.body());
            type = error.path("__type").asString("");
            type = type.substring(type.lastIndexOf('#') + 1);
        } catch (RuntimeException e) {
            // Not JSON; the status says enough.
        }
        String detail = " (" + (type.isEmpty() ? String.valueOf(response.status()) : type) + ": " + Http.error(response) + ")";
        return switch (type) {
            case "ResourceNotFoundException" -> new ConfigException("AWS Secrets Manager has no secret " + id + " in " + region
                + detail + ". Create it, or fix marlin.secrets.aws.secrets and marlin.secrets.aws.region.");
            case "AccessDeniedException" -> new ConfigException("AWS refused to read the secret " + id + detail + ". Give the"
                + " app's role secretsmanager:GetSecretValue on it, and kms:Decrypt on its key if it uses its own.");
            case "UnrecognizedClientException", "InvalidSignatureException", "ExpiredTokenException" -> new ConfigException(
                "AWS didn't accept the credentials reading " + id + detail + ". Check AWS_ACCESS_KEY_ID and"
                    + " AWS_SECRET_ACCESS_KEY, or the role the app runs with.");
            case "DecryptionFailure" -> new ConfigException("AWS couldn't decrypt the secret " + id + detail + ". Give the"
                + " app's role kms:Decrypt on the secret's KMS key.");
            default -> new ConfigException("AWS Secrets Manager answered " + response.status() + " for " + id + detail
                + ". Check marlin.secrets.aws.region and marlin.secrets.aws.endpoint.");
        };
    }
}
