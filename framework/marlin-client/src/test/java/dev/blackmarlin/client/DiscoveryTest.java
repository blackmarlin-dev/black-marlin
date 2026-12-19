package dev.blackmarlin.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.testing.StubServer;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Clients that call a service's instances: listed, looked up, or Kubernetes DNS (ADR 0032). */
class DiscoveryTest {

    private final StubServer one = StubServer.start();
    private final StubServer two = StubServer.start();

    @AfterEach
    void stop() {
        one.close();
        two.close();
    }

    private static Config config(String... args) {
        return Config.load(Path.of("build", "no-config"), args, Map.of(), DiscoveryTest.class.getClassLoader());
    }

    private static String closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }
    }

    @Test
    void callsAreSpreadOverTheListedInstances() {
        one.on("GET", "/ping").reply(200, Map.of("from", "one"));
        two.on("GET", "/ping").reply(200, Map.of("from", "two"));
        Config config = config("--marlin.clients.ledger.urls=" + one.url() + "," + two.url());
        try (Http ledger = Http.fromConfig(config, "ledger")) {
            for (int i = 0; i < 4; i++) {
                assertEquals(200, ledger.get("/ping").send().status());
            }
            assertEquals("ledger", ledger.service());
            assertNull(ledger.baseUrl());
        }
        assertEquals(2, one.requests().size());
        assertEquals(2, two.requests().size());
    }

    @Test
    void anInstanceThatIsDownIsSkippedAndTheCallRetriedOnAnother() throws Exception {
        two.on("GET", "/ping").reply(200, Map.of());
        String down = closedPort();
        try (Http ledger = Http.builder().name("ledger").urls("ledger", List.of(down, two.url())).build()) {
            for (int i = 0; i < 6; i++) {
                assertEquals(200, ledger.get("/ping").send().status(), "the call moves to the instance that's up");
            }
        }
        assertEquals(6, two.requests().size());
    }

    @Test
    void anInstanceAnswering503IsSkipped() {
        one.on("GET", "/ping").reply(503);
        two.on("GET", "/ping").reply(200, Map.of());
        try (Http ledger = Http.builder().urls("ledger", List.of(one.url(), two.url())).retry(Retry.of(1)).build()) {
            for (int i = 0; i < 5; i++) {
                assertEquals(200, ledger.get("/ping").send().status());
            }
        }
        assertEquals(1, one.requests().size(), "asked once, then skipped");
    }

    @Test
    void aPostIsNotSentTwiceAfterAnAnswer() {
        one.on("POST", "/pay").reply(503);
        two.on("POST", "/pay").reply(503);
        try (Http ledger = Http.builder().urls("ledger", List.of(one.url(), two.url())).build()) {
            var e = assertThrows(HttpCallException.Status.class, () -> ledger.post("/pay").body(Map.of("amount", 5)).send());
            assertEquals(503, e.status());
        }
        assertEquals(1, one.requests().size() + two.requests().size(), "a POST that was answered isn't retried");
    }

    @Test
    void aServiceNameIsLookedUpInConfig() {
        one.on("GET", "/orders").reply(200, List.of());
        Config config = config("--marlin.clients.payments.service=payments-api",
            "--marlin.discovery.services.payments-api=" + one.url());
        try (Http payments = Http.fromConfig(config, "payments")) {
            assertEquals(200, payments.get("/orders").send().status());
            assertEquals("payments-api", payments.service());
        }
    }

    @Test
    void inKubernetesTheNameIsTheServicesAddress() {
        Map<String, String> cluster = Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1");
        assertEquals(List.of(URI.create("http://payments")),
            Instances.fromConfig(config(), "payments", "payments", cluster).list());
        assertEquals(List.of(URI.create("http://payments.billing:8080")), Instances.fromConfig(
            config("--marlin.discovery.kubernetes.namespace=billing", "--marlin.discovery.kubernetes.port=8080"),
            "payments", "payments", cluster).list());
    }

    @Test
    void aServiceWithNowhereToFindItFailsAtStartupNamingTheWays() {
        var e = assertThrows(ConfigException.class, () -> Instances.fromConfig(config(), "payments", "payments", Map.of()));
        assertTrue(e.getMessage().contains("marlin.discovery.services.payments") && e.getMessage().contains("marlin-consul")
            && e.getMessage().contains("Kubernetes"), e.getMessage());
    }

    @Test
    void oneAddressSettingAtATime() {
        var both = assertThrows(ConfigException.class, () -> Http.fromConfig(
            config("--marlin.clients.x.url=http://a", "--marlin.clients.x.service=x"), "x"));
        assertTrue(both.getMessage().contains("Keep one"), both.getMessage());
        var none = assertThrows(ConfigException.class, () -> Http.fromConfig(config(), "x"));
        assertTrue(none.getMessage().contains("marlin.clients.x.service"), none.getMessage());
        var bad = assertThrows(ConfigException.class, () -> Http.fromConfig(config("--marlin.clients.x.urls=ftp://a"), "x"));
        assertTrue(bad.getMessage().contains("isn't an http(s) URL"), bad.getMessage());
    }

    @Test
    void aResolverIsAskedAgainAfterTheRefreshAndItsLastAnswerKeptWhenItFails() {
        AtomicLong now = new AtomicLong(1);
        List<List<URI>> answers = new ArrayList<>(List.of(List.of(URI.create("http://a")), List.of(URI.create("http://b"))));
        ServiceResolver resolver = service -> {
            if (answers.isEmpty()) {
                throw new IllegalStateException("registry down");
            }
            return answers.removeFirst();
        };
        Instances instances = new Instances("payments", resolver, Duration.ofSeconds(30), Duration.ofSeconds(30), now::get);
        assertEquals(List.of(URI.create("http://a")), instances.list());
        now.addAndGet(Duration.ofSeconds(10).toNanos());
        assertEquals(List.of(URI.create("http://a")), instances.list(), "not asked again before the refresh");
        now.addAndGet(Duration.ofSeconds(30).toNanos());
        assertEquals(List.of(URI.create("http://b")), instances.list());
        now.addAndGet(Duration.ofSeconds(30).toNanos());
        assertEquals(List.of(URI.create("http://b")), instances.list(), "the registry is down: keep what we had");
    }

    @Test
    void aResolverThatKnowsNoInstancesIsAskedAgainSoon() {
        AtomicLong now = new AtomicLong(1);
        List<List<URI>> answers = new ArrayList<>(List.of(List.of(), List.of(URI.create("http://a"))));
        Instances instances = new Instances("payments", service -> answers.removeFirst(), Duration.ofSeconds(30),
            Duration.ofSeconds(30), now::get);
        IllegalStateException none = assertThrows(IllegalStateException.class, () -> instances.pick(List.of()));
        assertTrue(none.getMessage().contains("Check that payments is running and registered"), none.getMessage());
        now.addAndGet(Duration.ofMillis(1500).toNanos());
        assertEquals(URI.create("http://a"), instances.pick(List.of()), "a service that just started is found within a second");
    }

    @Test
    void whenEveryInstanceFailedRecentlyOneIsStillTried() {
        AtomicLong now = new AtomicLong(1);
        Instances instances = new Instances("p", service -> List.of(URI.create("http://a"), URI.create("http://b")),
            Duration.ofSeconds(30), Duration.ofSeconds(30), now::get);
        instances.eject(URI.create("http://a"));
        now.addAndGet(1000);
        instances.eject(URI.create("http://b"));
        assertEquals(URI.create("http://a"), instances.pick(List.of()), "the one back soonest");
        assertEquals(URI.create("http://b"), instances.pick(List.of(URI.create("http://a"))), "not the one just tried");
        now.addAndGet(Duration.ofSeconds(31).toNanos());
        List<URI> picked = List.of(instances.pick(List.of()), instances.pick(List.of()));
        assertTrue(picked.contains(URI.create("http://a")) && picked.contains(URI.create("http://b")), "both back: " + picked);
    }
}
