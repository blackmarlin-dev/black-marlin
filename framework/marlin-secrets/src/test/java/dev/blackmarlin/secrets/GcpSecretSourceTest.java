package dev.blackmarlin.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** Google Secret Manager and its token endpoints, against a stub that checks what Google would. */
class GcpSecretSourceTest {

    private static final ClassLoader LOADER = GcpSecretSourceTest.class.getClassLoader();

    @TempDir
    Path dir;

    private HttpServer stub;
    private String base;
    private KeyPair keys;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final Map<String, String> secrets = new HashMap<>();

    @BeforeEach
    void start() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", this::answer);
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    private void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        calls.add(exchange.getRequestMethod() + " " + path + (auth == null ? "" : " [" + auth + "]"));
        int status = 404;
        String answer = "{\"error\":{\"code\":404,\"message\":\"Secret [" + path + "] not found or has no versions.\"}}";
        if (path.equals("/token")) {
            status = 400;
            answer = "{\"error\":\"invalid_grant\"}";
            if (validAssertion(body)) {
                status = 200;
                answer = "{\"access_token\":\"sa-token\",\"expires_in\":3599,\"token_type\":\"Bearer\"}";
            }
        } else if (path.startsWith("/computeMetadata/") && "Google".equals(exchange.getRequestHeaders().getFirst("Metadata-Flavor"))) {
            status = 200;
            answer = path.endsWith("/token") ? "{\"access_token\":\"md-token\",\"expires_in\":3599}" : "md-project";
        } else if (path.startsWith("/v1/") && auth != null && !auth.equals("Bearer md-token") && !auth.equals("Bearer sa-token")) {
            status = 403;
            answer = "{\"error\":{\"code\":403,\"message\":\"Permission denied\"}}";
        } else if (secrets.containsKey(path)) {
            byte[] data = secrets.get(path).getBytes(StandardCharsets.UTF_8);
            CRC32C crc = new CRC32C();
            crc.update(data);
            status = 200;
            answer = "{\"name\":\"x\",\"payload\":{\"data\":\"" + Base64.getEncoder().encodeToString(data)
                + "\",\"dataCrc32c\":\"" + crc.getValue() + "\"}}";
        }
        byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    /** What Google's token endpoint checks: the grant type, the RS256 signature and the claims. */
    private boolean validAssertion(String form) {
        Map<String, String> fields = new HashMap<>();
        for (String pair : form.split("&")) {
            String[] kv = pair.split("=", 2);
            fields.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        if (!"urn:ietf:params:oauth:grant-type:jwt-bearer".equals(fields.get("grant_type"))) {
            return false;
        }
        String[] jwt = fields.get("assertion").split("\\.");
        try {
            Signature rsa = Signature.getInstance("SHA256withRSA");
            rsa.initVerify(keys.getPublic());
            rsa.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
            JsonNode claims = Http.JSON.readTree(Base64.getUrlDecoder().decode(jwt[1]));
            return rsa.verify(Base64.getUrlDecoder().decode(jwt[2]))
                && claims.path("iss").asString().equals("app@my-project.iam.gserviceaccount.com")
                && claims.path("aud").asString().equals(base + "/token")
                && claims.path("scope").asString().equals(GoogleAuth.SCOPE)
                && claims.path("exp").asLong() - claims.path("iat").asLong() == 3600;
        } catch (Exception e) {
            return false;
        }
    }

    private Path keyFile() throws IOException {
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
            .encodeToString(keys.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        return Files.writeString(dir.resolve("key.json"), Http.JSON.writeValueAsString(Map.of("type", "service_account",
            "project_id", "my-project", "client_email", "app@my-project.iam.gserviceaccount.com", "private_key", pem,
            "token_uri", base + "/token")));
    }

    /** No gcloud login from this machine unless a test sets one. */
    private Map<String, String> env(String... pairs) {
        Map<String, String> env = new HashMap<>(Map.of("CLOUDSDK_CONFIG", dir.resolve("gcloud").toString()));
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return env;
    }

    private Config load(Map<String, String> env, String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "--marlin.secrets.gcp.endpoint=" + base;
        System.arraycopy(args, 0, all, 1, args.length);
        return Config.load(dir, all, env, LOADER);
    }

    @Test
    void aServiceAccountKeyReadsJsonAndPlainSecrets() throws Exception {
        secrets.put("/v1/projects/my-project/secrets/payments/versions/latest:access",
            "{\"payments.api-key\":\"sk_live_1\",\"DB_PASSWORD\":\"from-gcp\"}");
        secrets.put("/v1/projects/my-project/secrets/webhook-secret/versions/3:access", "whsec_3");
        Map<String, String> env = env("GOOGLE_APPLICATION_CREDENTIALS", keyFile().toString());

        Config config = load(env, "--marlin.secrets.gcp.secrets=payments,webhook-secret@3");
        assertEquals("sk_live_1", config.lookup("payments.api-key").orElseThrow());
        assertEquals("gcp secret payments", config.source("payments.api-key").orElseThrow());
        assertEquals("from-gcp", config.lookup("db.password").orElseThrow());
        assertEquals("whsec_3", config.lookup("webhook.secret").orElseThrow());
        assertEquals("gcp secret webhook-secret", config.lookupSource("webhook.secret").orElseThrow());
        assertTrue(config.isSecret("webhook.secret"));
        assertEquals(java.time.Duration.ofMinutes(5), config.secretsPoll().orElseThrow());

        load(env, "--marlin.secrets.gcp.secrets=payments");
        assertEquals(1, calls.stream().filter(c -> c.startsWith("POST /token")).count(), "the token is reused across loads");
        assertTrue(calls.stream().filter(c -> c.startsWith("GET /v1/")).allMatch(c -> c.endsWith("[Bearer sa-token]")), calls::toString);
    }

    @Test
    void workloadsUseTheMetadataServerAndItsProject() {
        secrets.put("/v1/projects/md-project/secrets/db-password/versions/latest:access", "from-metadata");
        Config config = load(env("GCE_METADATA_HOST", "127.0.0.1:" + stub.getAddress().getPort()),
            "--marlin.secrets.gcp.secrets=db-password");
        assertEquals("from-metadata", config.lookup("db.password").orElseThrow());
    }

    @Test
    void aMissingSecretOrCredentialsNamesTheFix() throws Exception {
        Map<String, String> env = env("GOOGLE_APPLICATION_CREDENTIALS", keyFile().toString());
        ConfigException missing = assertThrows(ConfigException.class, () -> load(env, "--marlin.secrets.gcp.secrets=nope"));
        assertTrue(missing.getMessage().startsWith("Google Secret Manager has no secret nope in project my-project (404:"),
            missing.getMessage());
        assertTrue(missing.getMessage().endsWith("Create it with `gcloud secrets create nope --project my-project`,"
            + " or fix marlin.secrets.gcp.secrets."), missing.getMessage());

        ConfigException none = assertThrows(ConfigException.class,
            () -> load(env("GCE_METADATA_HOST", "127.0.0.1:1"), "--marlin.secrets.gcp.secrets=payments"));
        assertTrue(none.getMessage().startsWith("There are no Google credentials"), none.getMessage());
        assertTrue(none.getMessage().contains("run `gcloud auth application-default login`"), none.getMessage());
    }
}
