package dev.blackmarlin.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.aws.SigV4;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** AWS Secrets Manager, emulated by moto in Docker. */
class AwsSecretSourceTest {

    private static final ClassLoader LOADER = AwsSecretSourceTest.class.getClassLoader();

    private static GenericContainer<?> moto;
    private static String endpoint;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        moto = new GenericContainer<>(DockerImageName.parse("motoserver/moto:5.2.7"))
            .withExposedPorts(5000)
            .waitingFor(Wait.forHttp("/moto-api/").forStatusCode(200));
        moto.start();
        endpoint = "http://" + moto.getHost() + ":" + moto.getMappedPort(5000);
    }

    @AfterAll
    static void stop() {
        moto.stop();
    }

    private static void call(String action, String json) throws Exception {
        URI uri = URI.create(endpoint + "/");
        SigV4 signer = new SigV4("test", "test", null, "eu-west-1", "secretsmanager");
        Map<String, String> headers = Map.of("content-type", "application/x-amz-json-1.1", "x-amz-target",
            "secretsmanager." + action);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.ofString(json))
            .header("Content-Type", "application/x-amz-json-1.1").header("X-Amz-Target", "secretsmanager." + action);
        signer.sign("POST", uri, headers, SigV4.sha256Hex(json.getBytes(StandardCharsets.UTF_8))).forEach(request::header);
        HttpResponse<String> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
    }

    /** Keys from the environment, and nothing from ~/.aws or instance metadata. */
    private static Map<String, String> env(Path dir, String... pairs) {
        Map<String, String> env = new HashMap<>(Map.of("AWS_ACCESS_KEY_ID", "test", "AWS_SECRET_ACCESS_KEY", "test",
            "AWS_REGION", "eu-west-1", "AWS_ENDPOINT_URL_SECRETS_MANAGER", endpoint,
            "AWS_SHARED_CREDENTIALS_FILE", dir.resolve("none").toString(), "AWS_EC2_METADATA_DISABLED", "true"));
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return env;
    }

    @Test
    void jsonSecretsSetTheirFieldsAndPlainOnesTheirName(@TempDir Path dir) throws Exception {
        call("CreateSecret", "{\"Name\":\"prod/payments\",\"SecretString\":"
            + "\"{\\\"payments.api-key\\\":\\\"sk_live_1\\\",\\\"DB_PASSWORD\\\":\\\"from-aws\\\",\\\"retries\\\":3}\"}");
        call("CreateSecret", "{\"Name\":\"prod/webhook.secret\",\"SecretString\":\"whsec_1\"}");
        String[] args = {"--marlin.secrets.aws.secrets=prod/payments,prod/webhook.secret", "--marlin.secrets.aws.poll=1m"};

        Config config = Config.load(dir, args, env(dir), LOADER);
        assertEquals("sk_live_1", config.lookup("payments.api-key").orElseThrow());
        assertEquals("aws secret prod/payments", config.source("payments.api-key").orElseThrow());
        assertEquals("from-aws", config.lookup("db.password").orElseThrow());
        assertEquals("3", config.lookup("retries").orElseThrow());
        assertEquals("whsec_1", config.lookup("webhook.secret").orElseThrow());
        assertTrue(config.isSecret("webhook.secret"));
        assertTrue(config.isSecret("db.password"));
        assertEquals(Duration.ofMinutes(1), config.secretsPoll().orElseThrow());

        // Rotated in Secrets Manager: the next load (a poll) reads the new value.
        call("PutSecretValue", "{\"SecretId\":\"prod/webhook.secret\",\"SecretString\":\"whsec_2\"}");
        assertEquals("whsec_2", Config.load(dir, args, env(dir), LOADER).lookup("webhook.secret").orElseThrow());

        Config overridden = Config.load(dir, args, env(dir, "DB_PASSWORD", "env"), LOADER);
        assertEquals("env", overridden.lookup("db.password").orElseThrow(), "the environment wins over AWS");
    }

    @Test
    void aMissingSecretOrRegionNamesTheFix(@TempDir Path dir) {
        ConfigException missing = assertThrows(ConfigException.class, () -> Config.load(dir,
            new String[] {"--marlin.secrets.aws.secrets=prod/missing"}, env(dir), LOADER));
        assertTrue(missing.getMessage().startsWith("AWS Secrets Manager has no secret prod/missing in eu-west-1"
            + " (ResourceNotFoundException"), missing.getMessage());
        assertTrue(missing.getMessage().endsWith("Create it, or fix marlin.secrets.aws.secrets and marlin.secrets.aws.region."),
            missing.getMessage());

        Map<String, String> noRegion = env(dir);
        noRegion.remove("AWS_REGION");
        ConfigException region = assertThrows(ConfigException.class, () -> Config.load(dir,
            new String[] {"--marlin.secrets.aws.secrets=prod/payments"}, noRegion, LOADER));
        assertTrue(region.getMessage().contains("Set marlin.secrets.aws.region or AWS_REGION"), region.getMessage());

        ConfigException poll = assertThrows(ConfigException.class, () -> Config.load(dir,
            new String[] {"--marlin.secrets.aws.secrets=prod/missing", "--marlin.secrets.aws.poll=often"}, env(dir), LOADER));
        assertTrue(poll.getMessage().contains("not a duration"), poll.getMessage());
    }
}
