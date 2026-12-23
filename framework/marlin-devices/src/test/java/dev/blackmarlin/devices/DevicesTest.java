package dev.blackmarlin.devices;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.devices.app.AuthController.Credentials;
import dev.blackmarlin.devices.app.AuthController.Refresh;
import dev.blackmarlin.devices.app.AuthController.SecondFactor;
import dev.blackmarlin.devices.app.DevicesController.Rename;
import dev.blackmarlin.devices.app.DevicesTestModule;
import dev.blackmarlin.devices.app.Notices;
import dev.blackmarlin.devices.app.SentCodes;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Devices on sign-in, the owner's list, signing out, new-device rules and trusted devices (ADR 0059). */
class DevicesTest {

    private static final String LAPTOP = "laptop-key-0123456789abcdef";
    private static final String PHONE = "phone-key-0123456789abcdefgh";
    private static final Credentials ADA = new Credentials("ada@example.com", "correct horse battery");

    private static TestApp start(String policy) {
        return TestApp.builder(DevicesTestModule.class).property("marlin.devices.new-device", policy).start();
    }

    /** A client on a device: its key, and what it declares. */
    private static TestClient on(TestApp app, String key, String details) {
        return app.client().withHeader("X-Device-Id", key)
            .withHeader("X-Marlin-Device", Base64.getUrlEncoder().withoutPadding().encodeToString(details.getBytes(StandardCharsets.UTF_8)));
    }

    private static TestClient laptop(TestApp app) {
        return on(app, LAPTOP, "{\"platform\":\"web\",\"browser\":\"Chrome\",\"os\":\"macOS\",\"timezone\":\"Africa/Lagos\"}");
    }

    private static TestClient phone(TestApp app) {
        return on(app, PHONE, "{\"platform\":\"android\",\"manufacturer\":\"Google\",\"model\":\"Pixel 8\"}");
    }

    private static Map<?, ?> signIn(TestClient client) {
        TestResponse response = client.post("/auth/sign-in", ADA);
        assertEquals(200, response.status(), response.body());
        return (Map<?, ?>) response.json();
    }

    private static TestClient bearer(TestClient client, Map<?, ?> tokens) {
        return client.withHeader("Authorization", "Bearer " + tokens.get("accessToken"));
    }

    @Test
    void signInRecordsTheDeviceAndItsOwnerSeesItNamed() {
        try (TestApp app = start("notify")) {
            app.client().post("/auth/register", ADA);
            TestClient me = bearer(laptop(app), signIn(laptop(app)));
            List<?> devices = (List<?>) me.get("/me/devices").json();
            assertEquals(1, devices.size());
            Map<?, ?> laptop = (Map<?, ?>) devices.getFirst();
            assertEquals("Chrome on macOS", laptop.get("name"));
            assertEquals(true, laptop.get("current"));
            // The first device isn't new to anyone: no notice.
            assertTrue(app.get(Notices.class).sent.isEmpty());

            Map<?, ?> context = (Map<?, ?>) me.get("/me/devices/context").json();
            assertEquals(laptop.get("id"), context.get("id"));
            assertEquals(true, context.get("isNew"));
            assertEquals("Africa/Lagos", context.get("timezone"));

            Map<?, ?> renamed = (Map<?, ?>) me.send("PATCH", "/me/devices/" + laptop.get("id"), new Rename("Work laptop")).json();
            assertEquals("Work laptop", renamed.get("name"));
            assertEquals(400, me.send("PATCH", "/me/devices/" + laptop.get("id"), new Rename(" ")).status());
        }
    }

    @Test
    void aNewDeviceIsAnnouncedAndCanBeSignedOutFromAnother() {
        try (TestApp app = start("notify")) {
            app.client().post("/auth/register", ADA);
            TestClient me = bearer(laptop(app), signIn(laptop(app)));
            Map<?, ?> phoneTokens = signIn(phone(app));
            assertEquals(List.of("ada@example.com Google Pixel 8"), app.get(Notices.class).sent);

            List<?> devices = (List<?>) me.get("/me/devices").json();
            String phoneId = devices.stream().map(Map.class::cast).filter(d -> d.get("current").equals(false))
                .map(d -> (String) d.get("id")).findFirst().orElseThrow();
            assertEquals(true, ((Map<?, ?>) me.delete("/me/devices/" + phoneId).json()).get("signedOut"));
            // The phone's refresh token was revoked with it.
            assertEquals(401, phone(app).post("/auth/refresh", new Refresh((String) phoneTokens.get("refreshToken"))).status());

            // Signing in again brings it back, and it's announced again.
            signIn(phone(app));
            assertEquals(2, app.get(Notices.class).sent.size());
            assertEquals(1, ((Number) ((Map<?, ?>) me.post("/me/devices/sign-out-others", null).json()).get("devices")).intValue());
        }
    }

    @Test
    void blockRefusesNewDevicesButNotTheFirst() {
        try (TestApp app = start("block")) {
            app.client().post("/auth/register", ADA);
            signIn(laptop(app));
            signIn(laptop(app));
            assertEquals(403, phone(app).post("/auth/sign-in", ADA).status());
            assertEquals(403, app.client().post("/auth/sign-in", ADA).status(), "a client without a device key is a new device");
        }
    }

    @Test
    void stepUpEmailsACodeToAnAccountWithoutASecondFactor() {
        try (TestApp app = start("step-up")) {
            app.client().post("/auth/register", ADA);
            signIn(laptop(app));
            Map<?, ?> challenge = signIn(phone(app));
            assertEquals(List.of("email"), challenge.get("methods"));
            String id = (String) challenge.get("challenge");
            assertEquals(204, phone(app).post("/auth/sign-in/send-code", new SecondFactor(id, "email", null)).status());
            TestResponse tokens = phone(app).post("/auth/sign-in/second-factor",
                new SecondFactor(id, "email", app.get(SentCodes.class).last()));
            assertEquals(200, tokens.status(), tokens.body());
            // Known now: the next sign-in on the phone goes straight through.
            assertTrue(((Map<?, ?>) signIn(phone(app))).containsKey("accessToken"));
        }
    }

    @Test
    void aTrustedDeviceSkipsTheSecondFactor() {
        try (TestApp app = start("notify")) {
            app.client().post("/auth/register", ADA);
            TestClient first = bearer(laptop(app), signIn(laptop(app)));
            first.post("/auth/email-codes", null);

            // Trusting needs a sign-in with the second factor.
            assertEquals(403, first.post("/me/devices/current/trust", null).status());
            Map<?, ?> challenge = signIn(laptop(app));
            String id = (String) challenge.get("challenge");
            laptop(app).post("/auth/sign-in/send-code", new SecondFactor(id, "email", null));
            Map<?, ?> tokens = (Map<?, ?>) laptop(app).post("/auth/sign-in/second-factor",
                new SecondFactor(id, "email", app.get(SentCodes.class).last())).json();
            Map<?, ?> trusted = (Map<?, ?>) bearer(laptop(app), tokens).post("/me/devices/current/trust", null).json();
            assertEquals(true, trusted.get("trusted"));

            assertTrue(signIn(laptop(app)).containsKey("accessToken"), "the trusted laptop skips the code");
            assertFalse(signIn(phone(app)).containsKey("accessToken"), "the phone is asked for it");
        }
    }

    @Test
    void lastSeenMovesWithOrdinaryRequests() throws InterruptedException {
        try (TestApp app = TestApp.builder(DevicesTestModule.class).property("marlin.devices.touch-every", "PT0.01S").start()) {
            app.client().post("/auth/register", ADA);
            TestClient me = bearer(laptop(app), signIn(laptop(app)));
            String before = (String) ((Map<?, ?>) ((List<?>) me.get("/me/devices").json()).getFirst()).get("lastSeen");
            Thread.sleep(50);
            // Listing devices doesn't read DeviceContext; the request is still seen.
            me.get("/me/devices");
            String after = (String) ((Map<?, ?>) ((List<?>) me.get("/me/devices").json()).getFirst()).get("lastSeen");
            assertTrue(java.time.Instant.parse(after).isAfter(java.time.Instant.parse(before)), before + " then " + after);
        }
    }

    @Test
    void theDevUiSeesTheLatestDevicesOnlyInDev() {
        try (TestApp app = TestApp.builder(DevicesTestModule.class).property("marlin.dev.enabled", "true").start()) {
            app.client().post("/auth/register", ADA);
            signIn(laptop(app));
            Map<?, ?> status = (Map<?, ?>) app.client().get("/_marlin/api/devices").json();
            assertEquals("notify", status.get("newDevice"));
            assertEquals("your NewDeviceNotice", status.get("notice"));
            Map<?, ?> device = (Map<?, ?>) ((List<?>) status.get("devices")).getFirst();
            assertEquals("Chrome on macOS", device.get("name"));
            assertFalse(device.containsKey("keyHash"), "the key's hash stays in the database");
        }
        try (TestApp app = start("notify")) {
            assertEquals(404, app.client().get("/_marlin/api/devices").status());
        }
    }
}
