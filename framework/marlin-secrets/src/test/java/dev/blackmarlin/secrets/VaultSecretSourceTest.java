package dev.blackmarlin.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** Vault KV v2 in Docker (dev mode), and the Kubernetes login against a stub. */
class VaultSecretSourceTest {

    private static final ClassLoader LOADER = VaultSecretSourceTest.class.getClassLoader();

    private static GenericContainer<?> vault;
    private static String address;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        vault = new GenericContainer<>(DockerImageName.parse("hashicorp/vault:2.2"))
            .withEnv("VAULT_DEV_ROOT_TOKEN_ID", "root-token")
            .withEnv("VAULT_DEV_LISTEN_ADDRESS", "0.0.0.0:8200")
            .withExposedPorts(8200)
            .waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200));
        vault.start();
        address = "http://" + vault.getHost() + ":" + vault.getMappedPort(8200);
    }

    @AfterAll
    static void stop() {
        vault.stop();
    }

    private static void put(String path, String json) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(address
                + "/v1/secret/data/" + path)).header("X-Vault-Token", "root-token")
            .POST(HttpRequest.BodyPublishers.ofString("{\"data\":" + json + "}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
    }

    private static Config load(Path dir, Map<String, String> env, String... args) {
        return Config.load(dir, args, env, LOADER);
    }

    @Test
    void kvSecretsAreReadMaskedAndBelowTheEnvironment(@TempDir Path dir) throws Exception {
        put("payments", "{\"payments.api-key\":\"sk_live_1\",\"DB_PASSWORD\":\"from-vault\"}");
        put("shared", "{\"payments.api-key\":\"sk_live_2\"}");
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application.yml"), "marlin.secrets.vault:\n  paths: [payments, shared]\n");
        Map<String, String> env = Map.of("VAULT_ADDR", address, "VAULT_TOKEN", "root-token");

        Config config = load(dir, env);
        assertEquals("sk_live_2", config.lookup("payments.api-key").orElseThrow(), "later paths win");
        assertEquals("vault secret/shared", config.source("payments.api-key").orElseThrow());
        assertEquals("from-vault", config.lookup("db.password").orElseThrow());
        assertEquals("vault secret/payments", config.lookupSource("db.password").orElseThrow());
        assertTrue(config.isSecret("payments.api-key"));
        assertTrue(config.isSecret("db.password"));
        assertEquals("******", config.describe().get("payments.api-key"));
        assertEquals(Duration.ofMinutes(5), config.secretsPoll().orElseThrow());

        Config overridden = load(dir, Map.of("VAULT_ADDR", address, "VAULT_TOKEN", "root-token", "DB_PASSWORD", "env"));
        assertEquals("env", overridden.lookup("db.password").orElseThrow(), "the environment wins over Vault");
    }

    @Test
    void aWrongTokenOrPathNamesTheFix(@TempDir Path dir) {
        String[] args = {"--marlin.secrets.vault.address=" + address, "--marlin.secrets.vault.paths=missing"};
        ConfigException missing = assertThrows(ConfigException.class,
            () -> load(dir, Map.of("VAULT_TOKEN", "root-token"), args));
        assertTrue(missing.getMessage().contains("Vault has no secret at secret/missing. Create it with"
            + " `vault kv put -mount=secret missing key=value`"), missing.getMessage());

        ConfigException refused = assertThrows(ConfigException.class,
            () -> load(dir, Map.of("VAULT_TOKEN", "wrong"), args));
        assertTrue(refused.getMessage().contains("Vault refused to read secret/missing (403)"), refused.getMessage());

        ConfigException noLogin = assertThrows(ConfigException.class, () -> load(dir, Map.of(), args));
        assertTrue(noLogin.getMessage().contains("Set VAULT_TOKEN, or marlin.secrets.vault.kubernetes-role"),
            noLogin.getMessage());

        ConfigException noPaths = assertThrows(ConfigException.class,
            () -> load(dir, Map.of("VAULT_TOKEN", "root-token"), "--marlin.secrets.vault.address=" + address));
        assertTrue(noPaths.getMessage().contains("marlin.secrets.vault.paths isn't"), noPaths.getMessage());
    }

    @Test
    void podsLogInWithTheirServiceAccountOncePerLease(@TempDir Path dir) throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            calls.add(path + " " + exchange.getRequestHeaders().getFirst("X-Vault-Namespace"));
            String answer;
            int status = 200;
            if (path.equals("/v1/auth/k8s/login")) {
                answer = body.contains("\"role\":\"payments\"") && body.contains("\"jwt\":\"sa-jwt\"")
                    ? "{\"auth\":{\"client_token\":\"pod-token\",\"lease_duration\":3600}}" : "{\"errors\":[\"bad login\"]}";
                status = answer.contains("pod-token") ? 200 : 400;
            } else if ("pod-token".equals(exchange.getRequestHeaders().getFirst("X-Vault-Token"))) {
                answer = "{\"data\":{\"data\":{\"payments.api-key\":\"from-pod\"}}}";
            } else {
                answer = "{\"errors\":[\"permission denied\"]}";
                status = 403;
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        stub.start();
        try {
            Path jwt = Files.writeString(dir.resolve("sa-token"), "sa-jwt\n");
            String[] args = {"--marlin.secrets.vault.address=http://127.0.0.1:" + stub.getAddress().getPort() + "/",
                "--marlin.secrets.vault.paths=payments", "--marlin.secrets.vault.kubernetes-role=payments",
                "--marlin.secrets.vault.kubernetes-mount=k8s", "--marlin.secrets.vault.kubernetes-token-file=" + jwt,
                "--marlin.secrets.vault.namespace=team-a", "--marlin.secrets.vault.poll=30s"};
            Config first = load(dir, Map.of(), args);
            Config second = load(dir, Map.of(), args);
            assertEquals("from-pod", first.lookup("payments.api-key").orElseThrow());
            assertEquals("from-pod", second.lookup("payments.api-key").orElseThrow());
            assertEquals(Duration.ofSeconds(30), second.secretsPoll().orElseThrow());
            assertEquals(List.of("/v1/auth/k8s/login team-a", "/v1/secret/data/payments team-a", "/v1/secret/data/payments team-a"),
                calls, "the login is reused until its lease runs low");
        } finally {
            stub.stop(0);
        }
    }
}
