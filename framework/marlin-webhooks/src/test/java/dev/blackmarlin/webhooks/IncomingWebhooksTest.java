package dev.blackmarlin.webhooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.webhooks.app.Handled;
import dev.blackmarlin.webhooks.app.WebhooksTestModule;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** @VerifyWebhook: each scheme's signature, timestamps, rotation and repeats (ADR 0060). */
class IncomingWebhooksTest {

    private static final String STANDARD = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static TestApp app;

    @BeforeAll
    static void start() {
        app = TestApp.builder(WebhooksTestModule.class).start();
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static List<String> handled() {
        return app.get(Handled.class).routes;
    }

    private static String hmac(String algorithm, String key, String data) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), algorithm));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static TestResponse standard(String id, long timestamp, String body, String secret) {
        String signature = StandardWebhooks.sign(List.of(secret), id, timestamp, body.getBytes(StandardCharsets.UTF_8));
        return app.client().withHeader(StandardWebhooks.ID, id).withHeader(StandardWebhooks.TIMESTAMP, Long.toString(timestamp))
            .withHeader(StandardWebhooks.SIGNATURE, signature).post("/incoming/standard", body);
    }

    @Test
    void aRefusedSignatureNamesTheSecretInTheLog() {
        assertEquals("Refused a github webhook: The webhook's signature doesn't match. If every delivery is refused, check that"
            + " marlin.webhooks.incoming.github.secret is the secret the sender signs with.",
            VerifyWebhookInterceptor.refusal("github", IncomingWebhook.MISMATCH));
        assertEquals("Refused a github webhook: Too old.", VerifyWebhookInterceptor.refusal("github", "Too old."));
    }

    @Test
    void standardWebhooksAreCheckedAndARepeatIsntHandledTwice() {
        long now = Instant.now().getEpochSecond();
        int before = handled().size();
        TestResponse ok = standard("msg_1", now, "{\"type\":\"invoice.paid\"}", STANDARD);
        assertEquals(200, ok.status(), ok.body());
        assertEquals("standard", ok.json(Map.class).get("handled"));

        TestResponse repeat = standard("msg_1", now, "{\"type\":\"invoice.paid\"}", STANDARD);
        assertEquals(200, repeat.status());
        assertEquals(Map.of("duplicate", true), repeat.json(Map.class));
        assertEquals(before + 1, handled().size(), "the repeat didn't reach the handler");

        TestResponse forged = standard("msg_2", now, "{\"type\":\"invoice.paid\"}", StandardWebhooks.newSecret());
        assertEquals(401, forged.status());
        assertTrue(forged.body().contains("signature doesn't match"), forged.body());

        TestResponse stale = standard("msg_3", now - 600, "{}", STANDARD);
        assertEquals(401, stale.status());
        // 600s, or a little more when a second ticks during the test.
        assertTrue(stale.body().matches("(?s).*60[0-9]s old.*") && stale.body().contains("marlin.webhooks.incoming.standard.tolerance"),
            stale.body());

        TestResponse unsigned = app.client().post("/incoming/standard", "{}");
        assertEquals(401, unsigned.status());
        assertTrue(unsigned.body().contains("webhook-signature"), unsigned.body());
        assertEquals(before + 1, handled().size());
    }

    @Test
    void stripeSignaturesWorkWithTheCurrentAndThePreviousSecret() {
        String body = "{\"id\":\"evt_1\",\"type\":\"charge.succeeded\"}";
        long t = Instant.now().getEpochSecond();
        TestClient client = app.client();
        for (String secret : List.of("whsec_test_new", "whsec_test_old")) {
            String header = "t=" + t + ",v1=" + hmac("HmacSHA256", secret, t + "." + body) + ",v0=ignored";
            TestResponse r = client.withHeader("Stripe-Signature", header).post("/incoming/stripe", body);
            assertEquals(200, r.status(), secret + ": " + r.body());
        }
        String wrong = "t=" + t + ",v1=" + hmac("HmacSHA256", "whsec_other", t + "." + body);
        assertEquals(401, client.withHeader("Stripe-Signature", wrong).post("/incoming/stripe", body).status());
        String old = "t=" + (t - 3600) + ",v1=" + hmac("HmacSHA256", "whsec_test_new", (t - 3600) + "." + body);
        assertEquals(401, client.withHeader("Stripe-Signature", old).post("/incoming/stripe", body).status());
    }

    @Test
    void gitHubAndPaystackSignTheBody() {
        String body = "{\"action\":\"opened\"}";
        TestResponse github = app.client().withHeader("X-Hub-Signature-256", "sha256=" + hmac("HmacSHA256", "github-test-secret", body))
            .withHeader("X-GitHub-Delivery", "d-1").post("/incoming/github", body);
        assertEquals(200, github.status(), github.body());
        TestResponse again = app.client().withHeader("X-Hub-Signature-256", "sha256=" + hmac("HmacSHA256", "github-test-secret", body))
            .withHeader("X-GitHub-Delivery", "d-1").post("/incoming/github", body);
        assertEquals(Map.of("duplicate", true), again.json(Map.class), "the same delivery id");
        assertEquals(401, app.client().withHeader("X-Hub-Signature-256", "sha256=00").post("/incoming/github", body).status());

        String charge = "{\"event\":\"charge.success\"}";
        TestResponse paystack = app.client().withHeader("x-paystack-signature", hmac("HmacSHA512", "sk_test_paystack", charge))
            .post("/incoming/paystack", charge);
        assertEquals(200, paystack.status(), paystack.body());
        assertEquals(401, app.client().withHeader("x-paystack-signature", hmac("HmacSHA512", "sk_live_other", charge))
            .post("/incoming/paystack", charge).status());
    }

    @Test
    void aConfiguredHmacSchemeAndAFailedHandlerCanBeSentAgain() throws Exception {
        String failing = "{\"fail\":true}";
        byte[] mac = HexFormat.of().parseHex(hmac("HmacSHA256", "partner-test-secret", failing));
        TestClient partner = app.client().withHeader("X-Partner-Signature", "sha256=" + Base64.getEncoder().encodeToString(mac))
            .withHeader("X-Partner-Delivery", "p-1");
        assertEquals(500, partner.post("/incoming/partner", failing).status());
        assertEquals(500, partner.post("/incoming/partner", failing).status(), "a failed delivery isn't remembered, so it runs again");

        String body = "{\"ok\":true}";
        byte[] good = HexFormat.of().parseHex(hmac("HmacSHA256", "partner-test-secret", body));
        TestResponse r = app.client().withHeader("X-Partner-Signature", "sha256=" + Base64.getEncoder().encodeToString(good))
            .withHeader("X-Partner-Delivery", "p-2").post("/incoming/partner", body);
        assertEquals(200, r.status(), r.body());
        assertEquals(401, app.client().withHeader("X-Partner-Signature", Base64.getEncoder().encodeToString(good))
            .post("/incoming/partner", body).status(), "without the prefix");
    }

    @Test
    void settingsThatAreMissingNameTheKey() {
        Config none = Config.load(Path.of("build/no-config"), new String[0], Map.of(), getClass().getClassLoader());
        var noSecret = assertThrows(ConfigException.class, () -> IncomingWebhook.fromConfig(none, "stripe"));
        assertTrue(noSecret.getMessage().contains("marlin.webhooks.incoming.stripe.secret")
            && noSecret.getMessage().contains("${STRIPE_WEBHOOK_SECRET}"), noSecret.getMessage());
        var noScheme = assertThrows(ConfigException.class, () -> IncomingWebhook.fromConfig(none, "partner"));
        assertTrue(noScheme.getMessage().contains("marlin.webhooks.incoming.partner.scheme"), noScheme.getMessage());
        Config noHeader = Config.load(Path.of("build/no-config"), new String[]{"--marlin.webhooks.incoming.x.scheme=hmac",
            "--marlin.webhooks.incoming.x.secret=s"}, Map.of(), getClass().getClassLoader());
        var header = assertThrows(ConfigException.class, () -> IncomingWebhook.fromConfig(noHeader, "x"));
        assertTrue(header.getMessage().contains("marlin.webhooks.incoming.x.header"), header.getMessage());
    }
}
