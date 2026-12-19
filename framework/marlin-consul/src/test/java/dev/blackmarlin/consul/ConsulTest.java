package dev.blackmarlin.consul;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.client.Http;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** Against a Consul agent in Docker, in dev mode: registering, looking up, and clients calling by name. */
class ConsulTest {

    @SuppressWarnings("resource")
    private static final GenericContainer<?> CONSUL = start();

    private static GenericContainer<?> start() {
        GenericContainer<?> consul = new GenericContainer<>(DockerImageName.parse("hashicorp/consul:1.22"))
            .withCommand("agent", "-dev", "-client", "0.0.0.0")
            .withExposedPorts(8500)
            .waitingFor(Wait.forLogMessage(".*Synced node info.*", 1));
        consul.start();
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(consul::stop));
        return consul;
    }

    private static String url() {
        return "http://" + CONSUL.getHost() + ":" + CONSUL.getMappedPort(8500);
    }

    private static Config config(String... args) {
        List<String> all = new ArrayList<>(List.of("--marlin.consul.url=" + url()));
        all.addAll(List.of(args));
        return Config.load(Path.of("build", "no-config"), all.toArray(String[]::new), Map.of(), ConsulTest.class.getClassLoader());
    }

    private static String name() {
        return "svc-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static ConsulRegistration registration(Config config) {
        return new ConsulRegistration(Consul.fromConfig(config).orElseThrow(), config);
    }

    private static ConsulResolver resolver(Config config) {
        return ConsulResolver.fromConfig(config).orElseThrow();
    }

    @Test
    void aRegisteredInstanceIsFoundUntilItIsRemoved() {
        String service = name();
        Config config = config("--app.name=" + service, "--marlin.consul.address=10.1.2.3", "--marlin.consul.check.enabled=false");
        ConsulRegistration registration = registration(config);
        registration.register(9000);
        assertEquals(List.of(URI.create("http://10.1.2.3:9000")), resolver(config).instances(service));

        registration.deregister();
        assertEquals(List.of(), resolver(config).instances(service));
    }

    @Test
    void anInstanceWhoseCheckFailsIsLeftOut() {
        String service = name();
        Config config = config("--app.name=" + service, "--marlin.consul.address=127.0.0.1",
            "--marlin.consul.check.interval=PT1H");
        ConsulRegistration registration = registration(config);
        registration.register(1);
        try {
            assertEquals(List.of(), resolver(config).instances(service), "a check is critical until it first passes");
        } finally {
            registration.deregister();
        }
    }

    @Test
    void theSchemeAndTagsAreRegistered() {
        String service = name();
        Config config = config("--marlin.consul.service=" + service, "--marlin.consul.address=10.0.0.9",
            "--marlin.consul.scheme=https", "--marlin.consul.tags=blue,eu", "--marlin.consul.check.enabled=false");
        ConsulRegistration registration = registration(config);
        Map<String, Object> entry = registration.entry(8443);
        assertEquals(service + "-10.0.0.9-8443", entry.get("ID"));
        assertEquals(List.of("blue", "eu"), entry.get("Tags"));
        registration.register(8443);
        try {
            assertEquals(List.of(URI.create("https://10.0.0.9:8443")), resolver(config).instances(service));
        } finally {
            registration.deregister();
        }
    }

    @Test
    void theCheckCallsReadiness() {
        Config config = config("--app.name=orders", "--marlin.consul.address=10.0.0.9", "--marlin.consul.check.interval=PT5S");
        @SuppressWarnings("unchecked")
        Map<String, Object> check = (Map<String, Object>) registration(config).entry(8080).get("Check");
        assertEquals("http://10.0.0.9:8080/health/ready", check.get("HTTP"));
        assertEquals("5000ms", check.get("Interval"));
        assertEquals("60000ms", check.get("DeregisterCriticalServiceAfter"));
    }

    @Test
    void aClientCallsAServiceItFindsInConsul() {
        String service = name();
        try (StubServer stub = StubServer.start()) {
            stub.on("GET", "/ping").reply(200, Map.of("ok", true));
            URI at = URI.create(stub.url());
            Config config = config("--app.name=" + service, "--marlin.consul.address=" + at.getHost(),
                "--marlin.consul.check.enabled=false", "--marlin.clients.ledger.service=" + service);
            ConsulRegistration registration = registration(config);
            registration.register(at.getPort());
            try (Http ledger = Http.fromConfig(config, "ledger")) {
                assertEquals(200, ledger.get("/ping").send().status());
            } finally {
                registration.deregister();
            }
            assertEquals(1, stub.requests().size());
        }
    }

    @Test
    void theAppRegistersWhenItListensAndLeavesWhenItStops() {
        String service = name();
        Config config = config();
        List<URI> found;
        try (TestApp app = TestApp.builder(AppModule.class).property("app.name", service).property("marlin.consul.url", url())
            .property("marlin.consul.register", "true").property("marlin.consul.address", "127.0.0.1")
            .property("marlin.consul.check.enabled", "false").start()) {
            assertTrue(app.app().ready());
            found = resolver(config).instances(service);
        }
        assertEquals(1, found.size(), found.toString());
        assertEquals("127.0.0.1", found.getFirst().getHost());
        assertTrue(found.getFirst().getPort() > 0);
        assertEquals(List.of(), resolver(config).instances(service));
    }

    @Test
    void testsDoNotRegisterUnlessAsked() {
        String service = name();
        try (TestApp app = TestApp.builder(AppModule.class).property("app.name", service).property("marlin.consul.url", url())
            .property("marlin.consul.check.enabled", "false").start()) {
            assertTrue(app.app().ready());
            assertEquals(List.of(), resolver(config()).instances(service));
        }
    }

    @Test
    void aConsulThatDoesNotAnswerIsNamed() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Config config = Config.load(Path.of("build", "no-config"), new String[] {"--marlin.consul.url=http://127.0.0.1:" + port},
            Map.of(), ConsulTest.class.getClassLoader());
        RuntimeException e = assertThrows(RuntimeException.class, () -> resolver(config).instances("orders"));
        assertTrue(e.getMessage().contains("marlin.consul.url"), e.getMessage());
    }

    @Test
    void settingsThatCannotWorkAreNamed() {
        ConfigException url = assertThrows(ConfigException.class, () -> Consul.fromConfig(Config.load(Path.of("build", "no-config"),
            new String[] {"--marlin.consul.url=localhost:8500"}, Map.of(), ConsulTest.class.getClassLoader())));
        assertTrue(url.getMessage().contains("http://localhost:8500"), url.getMessage());

        Config noName = Config.load(Path.of("build", "no-config"), new String[] {"--marlin.consul.url=" + url()}, Map.of(),
            ConsulTest.class.getClassLoader());
        ConfigException name = assertThrows(ConfigException.class, () -> registration(noName));
        assertTrue(name.getMessage().contains("app.name"), name.getMessage());
    }
}
