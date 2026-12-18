package dev.blackmarlin.aws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.blackmarlin.core.config.ConfigException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The standard chain, each source against a stub of the AWS endpoint it calls. */
class CredentialsChainTest {

    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");

    @TempDir
    Path dir;

    private HttpServer stub;
    private String base;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final Map<String, String> answers = new HashMap<>();
    private final AtomicReference<String> expiration = new AtomicReference<>("2026-12-18T11:00:00Z");

    @BeforeEach
    void start() throws IOException {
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
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
        calls.add(key + (body.isEmpty() ? "" : " " + body) + header(exchange, "Authorization")
            + header(exchange, "X-aws-ec2-metadata-token"));
        String answer = answers.getOrDefault(key, "").replace("EXPIRATION", expiration.get());
        byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(answers.containsKey(key) ? 200 : 404, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String header(HttpExchange exchange, String name) {
        String value = exchange.getRequestHeaders().getFirst(name);
        return value == null ? "" : " [" + name + ": " + value + "]";
    }

    /** No ~/.aws/credentials and no instance metadata unless a test sets them. */
    private Map<String, String> env(String... pairs) {
        Map<String, String> env = new HashMap<>(Map.of("AWS_SHARED_CREDENTIALS_FILE", dir.resolve("none").toString(),
            "AWS_EC2_METADATA_DISABLED", "true"));
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return env;
    }

    private static CredentialsChain chain(Map<String, String> env, Clock clock) {
        return new CredentialsChain(name -> Optional.ofNullable(env.get(name)), clock);
    }

    private static Clock at(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    @Test
    void environmentKeysComeFirst() {
        AwsCredentials keys = chain(env("AWS_ACCESS_KEY_ID", "AKIA1", "AWS_SECRET_ACCESS_KEY", "s1", "AWS_SESSION_TOKEN", "t1",
            "AWS_ROLE_ARN", "arn:aws:iam::1:role/ignored", "AWS_WEB_IDENTITY_TOKEN_FILE", "/nowhere"), at(NOW)).credentials();
        assertEquals(new AwsCredentials("AKIA1", "s1", "t1", null), keys);
        assertFalse(keys.toString().contains("s1"), "the secret key is never shown");
        assertTrue(calls.isEmpty());

        ConfigException half = assertThrows(ConfigException.class,
            () -> chain(env("AWS_ACCESS_KEY_ID", "AKIA1"), at(NOW)).credentials());
        assertTrue(half.getMessage().contains("AWS_SECRET_ACCESS_KEY isn't"), half.getMessage());
    }

    @Test
    void podsAssumeTheirRoleWithTheWebIdentityTokenAndRefreshBeforeItExpires() throws IOException {
        Path token = Files.writeString(dir.resolve("token"), "eks-jwt\n");
        answers.put("POST /", "<AssumeRoleWithWebIdentityResponse><AssumeRoleWithWebIdentityResult><Credentials>"
            + "<AccessKeyId>ASIA1</AccessKeyId><SecretAccessKey>sts-secret</SecretAccessKey>"
            + "<SessionToken>sess&amp;ion</SessionToken><Expiration>EXPIRATION</Expiration>"
            + "</Credentials></AssumeRoleWithWebIdentityResult></AssumeRoleWithWebIdentityResponse>");
        Map<String, String> env = env("AWS_WEB_IDENTITY_TOKEN_FILE", token.toString(), "AWS_ROLE_ARN",
            "arn:aws:iam::1:role/payments", "AWS_ROLE_SESSION_NAME", "pod-1", "AWS_ENDPOINT_URL_STS", base);
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        CredentialsChain chain = new CredentialsChain(name -> Optional.ofNullable(env.get(name)), new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        });

        AwsCredentials first = chain.credentials();
        assertEquals(new AwsCredentials("ASIA1", "sts-secret", "sess&ion", Instant.parse("2026-12-18T11:00:00Z")), first);
        assertEquals(List.of("POST / Action=AssumeRoleWithWebIdentity&Version=2011-06-15&RoleArn=arn%3Aaws%3Aiam%3A%3A1"
            + "%3Arole%2Fpayments&RoleSessionName=pod-1&WebIdentityToken=eks-jwt"), calls);

        now.set(Instant.parse("2026-12-18T10:50:00Z"));
        assertEquals(first, chain.credentials(), "kept while more than five minutes are left");
        assertEquals(1, calls.size());

        expiration.set("2026-12-18T12:00:00Z");
        now.set(Instant.parse("2026-12-18T10:56:00Z"));
        assertEquals(Instant.parse("2026-12-18T12:00:00Z"), chain.credentials().expiration(), "refreshed near the end");
        assertEquals(2, calls.size());

        // STS down: the current credentials still work until they expire.
        answers.clear();
        now.set(Instant.parse("2026-12-18T11:56:00Z"));
        assertEquals(Instant.parse("2026-12-18T12:00:00Z"), chain.credentials().expiration());
        now.set(Instant.parse("2026-12-18T12:00:01Z"));
        ConfigException refused = assertThrows(ConfigException.class, chain::credentials);
        assertTrue(refused.getMessage().contains("STS refused to let this pod assume arn:aws:iam::1:role/payments"),
            refused.getMessage());
    }

    @Test
    void theSharedCredentialsFileReadsTheProfile() throws IOException {
        Path file = Files.writeString(dir.resolve("credentials"), """
            [default]
            aws_access_key_id = AKIADEFAULT
            aws_secret_access_key = default-secret

            [staging]
            # the staging account
            aws_access_key_id=AKIASTAGING
            aws_secret_access_key=staging-secret
            """);
        assertEquals("AKIADEFAULT", chain(env("AWS_SHARED_CREDENTIALS_FILE", file.toString()), at(NOW)).credentials().accessKey());
        AwsCredentials staging = chain(env("AWS_SHARED_CREDENTIALS_FILE", file.toString(), "AWS_PROFILE", "staging"), at(NOW))
            .credentials();
        assertEquals(new AwsCredentials("AKIASTAGING", "staging-secret", null, null), staging);
    }

    @Test
    void containersAskTheirEndpointWithTheAuthorizationToken() throws IOException {
        answers.put("GET /creds", "{\"AccessKeyId\":\"ASIAECS\",\"SecretAccessKey\":\"ecs-secret\",\"Token\":\"ecs-token\","
            + "\"Expiration\":\"EXPIRATION\"}");
        Path token = Files.writeString(dir.resolve("auth"), "pod-identity-token\n");
        AwsCredentials keys = chain(env("AWS_CONTAINER_CREDENTIALS_FULL_URI", base + "/creds",
            "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", token.toString()), at(NOW)).credentials();
        assertEquals(new AwsCredentials("ASIAECS", "ecs-secret", "ecs-token", Instant.parse("2026-12-18T11:00:00Z")), keys);
        assertEquals(List.of("GET /creds [Authorization: pod-identity-token]"), calls);
    }

    @Test
    void ec2InstancesUseImdsV2() {
        answers.put("PUT /latest/api/token", "imds-token");
        answers.put("GET /latest/meta-data/iam/security-credentials/", "app-role\n");
        answers.put("GET /latest/meta-data/iam/security-credentials/app-role", "{\"Code\":\"Success\",\"AccessKeyId\":"
            + "\"ASIAEC2\",\"SecretAccessKey\":\"ec2-secret\",\"Token\":\"ec2-token\",\"Expiration\":\"EXPIRATION\"}");
        Map<String, String> env = env("AWS_EC2_METADATA_SERVICE_ENDPOINT", base);
        env.remove("AWS_EC2_METADATA_DISABLED");
        AwsCredentials keys = chain(env, at(NOW)).credentials();
        assertEquals("ASIAEC2", keys.accessKey());
        assertEquals("ec2-token", keys.sessionToken());
        assertEquals(List.of("PUT /latest/api/token", "PUT /latest/api/token",
            "GET /latest/meta-data/iam/security-credentials/ [X-aws-ec2-metadata-token: imds-token]",
            "GET /latest/meta-data/iam/security-credentials/app-role [X-aws-ec2-metadata-token: imds-token]"), calls);
    }

    @Test
    void nothingFoundNamesEveryWayToProvideCredentials() {
        Map<String, String> env = env("AWS_EC2_METADATA_SERVICE_ENDPOINT", base + "/no-imds");
        env.remove("AWS_EC2_METADATA_DISABLED");
        ConfigException none = assertThrows(ConfigException.class, () -> chain(env, at(NOW)).credentials());
        assertTrue(none.getMessage().startsWith("No AWS credentials found. Set AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY,"),
            none.getMessage());
    }
}
