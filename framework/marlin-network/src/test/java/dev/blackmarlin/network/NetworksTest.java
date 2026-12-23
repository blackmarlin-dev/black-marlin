package dev.blackmarlin.network;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.network.app.NetworkTestModule;
import dev.blackmarlin.network.app.TestClock;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** NetworkContext from the IP files, the Tor list and a provider, and sightings per account (ADR 0059). */
class NetworksTest {

    private static final TestUser ADA = TestUser.of("ada");

    private static TestClient from(TestApp app, String ip) {
        return app.client().withHeader("X-Forwarded-For", ip);
    }

    /** A Flag as JSON. */
    private static Map<String, Object> flag(boolean value, String source) {
        Map<String, Object> json = new java.util.HashMap<>();
        json.put("value", value);
        json.put("source", source);
        return json;
    }

    private static Map<?, ?> network(TestClient client) {
        var response = client.get("/network");
        assertEquals(200, response.status(), response.body());
        return (Map<?, ?>) response.json();
    }

    /** Read from Lagos, so the read adds no address of its own. */
    private static List<?> sightings(TestApp app) {
        return (List<?>) from(app, "41.58.3.4").as(ADA).get("/network/sightings").json();
    }

    @Test
    void businessLogicSeesTheNetworkLookedUp() {
        try (TestApp app = TestApp.builder(NetworkTestModule.class).start()) {
            Map<?, ?> lagos = network(from(app, "41.58.3.4").as(ADA));
            assertEquals("41.58.3.4", lagos.get("ip"));
            assertEquals(4, ((Number) lagos.get("version")).intValue());
            assertEquals(29465, ((Number) lagos.get("asn")).intValue());
            assertEquals("MTN NIGERIA", lagos.get("isp"));
            assertEquals("NG", lagos.get("country"));
            assertEquals("Lagos", lagos.get("region"));
            assertEquals("Lagos", lagos.get("city"));
            assertEquals(flag(false, "LOOKED_UP"), lagos.get("tor"));
            assertEquals(flag(false, null), lagos.get("vpn"), "the provider doesn't know");
            assertEquals(false, lagos.get("newForAccount"), "an account's first address is never new");

            Map<?, ?> tor = network(from(app, "185.220.101.1").as(ADA));
            assertEquals(flag(true, "LOOKED_UP"), tor.get("tor"));
            assertEquals("DE", tor.get("country"));
            assertEquals(true, tor.get("newForAccount"));

            Map<?, ?> vpn = network(from(app, "102.89.4.5").as(ADA));
            assertEquals(flag(true, "LOOKED_UP"), vpn.get("vpn"));
            assertEquals(flag(false, "LOOKED_UP"), vpn.get("proxy"));

            Map<?, ?> v6 = network(from(app, "2c0f:f4c0::1").as(ADA));
            assertEquals(6, ((Number) v6.get("version")).intValue());
            assertEquals("MTN NIGERIA", v6.get("isp"));
        }
    }

    @Test
    void sightingsAreKeptPerAddressAndWrittenAtMostEveryFewMinutes() {
        try (TestApp app = TestApp.builder(NetworkTestModule.class).start()) {
            TestClock clock = app.get(TestClock.class);
            TestClient lagos = from(app, "41.58.3.4").as(ADA);
            network(lagos);
            network(lagos);
            network(lagos);
            List<?> seen = sightings(app);
            assertEquals(1, seen.size(), seen.toString());
            Map<?, ?> row = (Map<?, ?>) seen.getFirst();
            assertEquals("41.58.3.4", row.get("ip"));
            assertEquals(1, ((Number) row.get("count")).intValue(), "the same address within touch-every is written once");
            assertEquals("", row.get("deviceId"), "no device without marlin-devices");
            assertEquals("MTN NIGERIA", ((Map<?, ?>) row.get("details")).get("isp"));

            clock.advance(Duration.ofMinutes(6));
            network(lagos);
            assertEquals(2, ((Number) ((Map<?, ?>) sightings(app).getFirst()).get("count")).intValue());

            // A new address is new for a day, then usual.
            TestClient abroad = from(app, "185.220.101.1").as(ADA);
            assertEquals(true, network(abroad).get("newForAccount"));
            clock.advance(Duration.ofDays(2));
            assertEquals(false, network(abroad).get("newForAccount"));
            assertEquals(2, sightings(app).size());
        }
    }

    @Test
    void anonymousCallersAreLookedUpButNotRecorded() {
        try (TestApp app = TestApp.builder(NetworkTestModule.class).start()) {
            Map<?, ?> anonymous = (Map<?, ?>) from(app, "41.58.3.4").get("/network/anonymous").json();
            assertEquals("MTN NIGERIA", anonymous.get("isp"));
            assertEquals(false, anonymous.get("newForAccount"));
            assertEquals(List.of(), sightings(app));
        }
    }

    @Test
    void oldSightingsAreDeleted() {
        try (TestApp app = TestApp.builder(NetworkTestModule.class).property("marlin.network.retention", "P30D").start()) {
            TestClock clock = app.get(TestClock.class);
            network(from(app, "41.58.3.4").as(ADA));
            clock.advance(Duration.ofDays(31));
            network(from(app, "2c0f:f4c0::1").as(ADA));
            List<?> seen = sightings(app);
            assertEquals(1, seen.size(), seen.toString());
            assertEquals("2c0f:f4c0::1", ((Map<?, ?>) seen.getFirst()).get("ip"));
        }
    }

    @Test
    void theDevUiSeesTheSourcesAndSightingsOnlyInDev() {
        try (TestApp app = TestApp.builder(NetworkTestModule.class).property("marlin.dev.enabled", "true").start()) {
            network(from(app, "41.58.3.4").as(ADA));
            Map<?, ?> status = (Map<?, ?>) app.client().get("/_marlin/api/network").json();
            assertEquals("GeoLite2-ASN", ((Map<?, ?>) status.get("asnDatabase")).get("type"));
            assertEquals(Map.of("enabled", true, "loaded", true, "addresses", 1L), status.get("tor"));
            assertEquals(true, status.get("intelligence"));
            assertEquals(1, ((List<?>) status.get("sightings")).size());
        }
        try (TestApp app = TestApp.builder(NetworkTestModule.class).start()) {
            assertEquals(404, app.client().get("/_marlin/api/network").status());
        }
    }
}
