package dev.blackmarlin.firebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.firebase.app.FirebaseTestModule;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Push through FCM's HTTP v1 API, tokens, retries and topics (ADR 0063 phase 2). */
class PushTest {

    private static final String SEND = "/v1/projects/demo-shop/messages:send";
    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");

    private StubServer google;
    private final InMemoryPushTokens tokens = new InMemoryPushTokens();

    @BeforeEach
    void start() {
        google = StubServer.start();
        google.on("POST", "/token").reply(200, Map.of("access_token", "test-access-token", "expires_in", 3600));
    }

    @AfterEach
    void stop() {
        google.close();
    }

    private Push.Builder push() throws Exception {
        return Push.builder().projectId("demo-shop").credentials(credentials()).tokens(tokens)
            .clock(Clock.fixed(NOW, ZoneOffset.UTC)).api(google.url(), google.url());
    }

    private List<StubServer.Request> sends() {
        return google.requests().stream().filter(r -> r.path().equals(SEND)).toList();
    }

    @Test
    void aMessageIsSentInFcmsFormatForAndroidApnsAndWebAlike() throws Exception {
        google.on("POST", SEND).reply(200, Map.of("name", "projects/demo-shop/messages/1"));
        PushMessage message = PushMessage.builder().token("device-token-ada")
            .notification("Order shipped", "Your order 1042 is on its way").data("orderId", "1042")
            .ttl(Duration.ofHours(4)).collapseKey("order-1042").highPriority()
            .apns(Map.of("payload", Map.of("aps", Map.of("sound", "default")))).build();

        PushResult result = push().build().send(message);

        assertEquals(new PushResult.Sent("token …en-ada", "projects/demo-shop/messages/1"), result);
        StubServer.Request sent = sends().getFirst();
        assertEquals("Bearer test-access-token", sent.header("Authorization").orElseThrow());
        assertEquals(Map.of("message", Map.of(
            "token", "device-token-ada",
            "notification", Map.of("title", "Order shipped", "body", "Your order 1042 is on its way"),
            "data", Map.of("orderId", "1042"),
            "android", Map.of("ttl", "14400s", "collapse_key", "order-1042", "priority", "high"),
            "apns", Map.of("headers", Map.of("apns-expiration", String.valueOf(NOW.getEpochSecond() + 14400),
                "apns-collapse-id", "order-1042", "apns-priority", "10"), "payload", Map.of("aps", Map.of("sound", "default"))),
            "webpush", Map.of("headers", Map.of("TTL", "14400", "Topic", "order-1042", "Urgency", "high"))
        )), Json.parse(sent.text()));

        IllegalStateException two = assertThrows(IllegalStateException.class,
            () -> PushMessage.builder().token("a").topic("news").build());
        assertEquals("A push message goes to one of a token, a topic or a condition, not 2 of them. Send it once for each.",
            two.getMessage());
    }

    @Test
    void anAccountsDevicesEachGetItAndGoneTokensAreDeleted() throws Exception {
        tokens.register("acc-ada", "token-phone", "android", NOW);
        tokens.register("acc-ada", "token-laptop", "web", NOW.plusSeconds(1));
        google.on("POST", SEND).reply(200, Map.of("name", "projects/demo-shop/messages/2"))
            .reply(404, Map.of("error", Map.of("code", 404, "message", "Requested entity was not found.", "status",
                "NOT_FOUND", "details", List.of(Map.of("@type", "type.googleapis.com/google.firebase.fcm.v1.FcmError",
                    "errorCode", "UNREGISTERED")))));

        List<PushResult> results = push().concurrency(1).build()
            .sendToAccount("acc-ada", PushMessage.builder().notification("Hi", "Ada").build());

        // Sent in parallel, so either device may get FCM's first answer.
        assertEquals(1, results.stream().filter(PushResult.Sent.class::isInstance).count(), results.toString());
        PushResult.Unregistered gone = (PushResult.Unregistered) results.stream()
            .filter(PushResult.Unregistered.class::isInstance).findFirst().orElseThrow();
        String kept = gone.target().equals("token …-phone") ? "token-laptop" : "token-phone";
        assertEquals(List.of(kept), tokens.forAccount("acc-ada").stream().map(PushTokens.PushToken::token).toList());
    }

    @Test
    void aBusyFcmIsAskedAgainAfterItsRetryAfterThroughTheQueue() throws Exception {
        tokens.register("acc-ada", "token-phone", "android", NOW);
        google.on("POST", SEND).reply(503, Map.of("error", Map.of("code", 503, "message", "The service is unavailable.",
            "status", "UNAVAILABLE"))).header("Retry-After", "1")
            .reply(200, Map.of("name", "projects/demo-shop/messages/3"));
        Config config = Config.load(Path.of("build/no-config"), new String[0], Map.of(), getClass().getClassLoader());
        Queues queues = Queues.builder().fromConfig(config).build();
        try {
            Push push = push().queues(queues).build();
            queues.attach(List.of(), null);
            queues.onStart();
            push.queueToAccount("acc-ada", PushMessage.builder().notification("Hi", "Ada").build());
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (sends().size() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(2, sends().size(), "sent again after Retry-After");
            assertEquals("token-phone", ((Map<?, ?>) ((Map<?, ?>) Json.parse(sends().get(1).text())).get("message")).get("token"));
            assertTrue(queues.awaitIdle(Duration.ofSeconds(5)));
        } finally {
            queues.onStop();
        }
    }

    @Test
    void tokensAreSubscribedToTopicsAThousandAtATime() throws Exception {
        google.on("POST", "/iid/v1:batchAdd").reply(200, Map.of("results", List.of(Map.of(), Map.of("error", "NOT_FOUND"))));

        Push.TopicResult result = push().build().subscribe("news", List.of("token-a", "token-b"));

        assertEquals(new Push.TopicResult(1, Map.of("token-b", "NOT_FOUND")), result);
        StubServer.Request request = google.lastRequest();
        assertEquals("true", request.header("access_token_auth").orElseThrow());
        assertEquals(Map.of("to", "/topics/news", "registration_tokens", List.of("token-a", "token-b")), Json.parse(request.text()));
        IllegalArgumentException prefixed = assertThrows(IllegalArgumentException.class,
            () -> push().build().subscribe("/topics/news", List.of("t")));
        assertEquals("A topic name uses letters, digits and -_.~% only, without /topics/, not /topics/news.",
            prefixed.getMessage());
    }

    @Test
    void theCallerRegistersAndRemovesTheirDevicesTokenOverHttp() throws Exception {
        Push push = push().build();
        try (TestApp app = TestApp.builder(FirebaseTestModule.class).override(Push.class, push).start()) {
            var ada = app.client().as(TestUser.of("acc-ada"));
            TestResponse added = ada.post("/me/push-tokens", Map.of("token", "token-phone", "platform", "android"));
            assertEquals(204, added.status(), added.body());
            assertEquals("android", tokens.forAccount("acc-ada").getFirst().platform());
            assertEquals(400, ada.post("/me/push-tokens", Map.of("token", "t", "platform", "fridge")).status());
            TestResponse notTheirs = app.client().as(TestUser.of("acc-bo")).delete("/me/push-tokens?token=token-phone");
            assertEquals(404, notTheirs.status());
            assertTrue(notTheirs.body().contains("You have no such push token. Register it with POST /me/push-tokens."),
                notTheirs.body());
            assertEquals(204, ada.delete("/me/push-tokens?token=token-phone").status());
            assertTrue(tokens.forAccount("acc-ada").isEmpty());
        }
    }

    @Test
    void fakeFirebaseKeepsPushesAndAnswersForUninstalledDevices() {
        FakeFirebase firebase = FakeFirebase.project("demo-shop", "123456789");
        Push push = firebase.push().tokens(tokens).build();
        try (TestApp app = TestApp.builder(FirebaseTestModule.class).override(Push.class, push).start()) {
            var ada = app.client().as(TestUser.of("acc-ada"));
            ada.post("/me/push-tokens", Map.of("token", "token-phone", "platform", "android"));
            ada.post("/me/push-tokens", Map.of("token", "token-old-tablet", "platform", "android"));
            firebase.unregister("token-old-tablet");

            List<PushResult> results = push.sendToAccount("acc-ada",
                PushMessage.builder().notification("Order shipped", "1042 is on its way").build());

            assertEquals(1, results.stream().filter(r -> r instanceof PushResult.Sent).count(), results.toString());
            assertEquals("Order shipped", firebase.pushedTo("token-phone").getFirst().title());
            assertEquals(1, firebase.pushed().size());
            assertEquals(List.of("token-phone"), tokens.forAccount("acc-ada").stream().map(PushTokens.PushToken::token).toList(),
                "the uninstalled device's token is deleted");
            assertEquals(1, push.subscribe("news", List.of("token-phone")).succeeded());
            assertEquals(java.util.Set.of("token-phone"), firebase.subscribers("news"));
        }
    }

    @Test
    void theDevUiListsPushesWithFcmsAnswer() throws Exception {
        google.on("POST", SEND).reply(400, Map.of("error", Map.of("code", 400, "status", "INVALID_ARGUMENT",
            "message", "Invalid value at 'message.data[0].value'")));
        Push push = push().build();
        try (TestApp app = TestApp.builder(FirebaseTestModule.class).override(Push.class, push)
            .property("marlin.dev.enabled", "true").start()) {
            push.send(PushMessage.builder().topic("news").data("n", "1").build());
            Map<?, ?> body = (Map<?, ?>) app.client().get("/_marlin/api/firebase").json();
            assertEquals(true, body.get("push"));
            Map<?, ?> check = (Map<?, ?>) ((List<?>) body.get("checks")).getFirst();
            assertEquals(Map.of("kind", "push", "who", "topic news", "ok", false,
                "reason", "400 INVALID_ARGUMENT: Invalid value at 'message.data[0].value'"), Map.of("kind", check.get("kind"),
                "who", check.get("who"), "ok", check.get("ok"), "reason", check.get("reason")));
        }
    }

    @Test
    void databaseTokensMoveToTheAccountThatRegistersThem() throws Exception {
        Db db = Db.builder().url("jdbc:h2:mem:push-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
        try (InputStream in = Push.class.getResourceAsStream("marlin_push_tokens.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^\\s*--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        }
        DatabasePushTokens store = new DatabasePushTokens(db);
        store.register("acc-ada", "token-phone", "android", NOW);
        store.register("acc-bo", "token-phone", "android", NOW.plusSeconds(5));
        assertTrue(store.forAccount("acc-ada").isEmpty(), "the device changed hands");
        assertEquals(List.of(new PushTokens.PushToken("token-phone", "acc-bo", "android", NOW.plusSeconds(5))),
            store.forAccount("acc-bo"));
        assertEquals(false, store.remove("acc-ada", "token-phone"));
        store.remove("token-phone");
        assertTrue(store.forAccount("acc-bo").isEmpty());
        db.close();
    }

    private FirebaseCredentials credentials() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(
            generator.generateKeyPair().getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        return FirebaseCredentials.serviceAccount(Json.write(Map.of("type", "service_account", "private_key", pem,
            "client_email", "firebase-adminsdk@demo-shop.iam.gserviceaccount.com", "token_uri", google.url() + "/token")),
            HttpClient.newHttpClient(), Clock.systemUTC());
    }
}
