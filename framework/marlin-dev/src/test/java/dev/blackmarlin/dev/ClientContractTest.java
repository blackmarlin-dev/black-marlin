package dev.blackmarlin.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.dev.app.DevTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code /_marlin/client.json}, which {@code marlin ts-client --from <url>} reads. */
@SuppressWarnings("unchecked")
class ClientContractTest {

    @Test
    void itsOffOutsideDevUnlessTurnedOn() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            assertEquals(404, app.client().get("/_marlin/client.json").status());
        }
    }

    @Test
    void turnedOnItNeedsTheTokenAndHoldsOnlyWhatAClientNeeds() {
        try (TestApp app = TestApp.builder(DevTestModule.class)
                .property("marlin.client.contract.enabled", "true")
                .property("marlin.client.contract.token", "team-secret")
                .property("app.name", "shop")
                .start()) {
            TestResponse missing = app.client().get("/_marlin/client.json");
            assertEquals(401, missing.status());
            assertEquals("Bearer", missing.header("WWW-Authenticate").orElseThrow());
            assertEquals(401, app.client().withHeader("Authorization", "Bearer wrong").get("/_marlin/client.json").status());

            TestResponse ok = app.client().withHeader("Authorization", "Bearer team-secret").get("/_marlin/client.json");
            assertEquals(200, ok.status());
            Map<String, Object> contract = (Map<String, Object>) ok.json();
            assertEquals("client-contract/1", contract.get("marlin"));
            assertEquals("shop", contract.get("app"));
            List<Map<String, Object>> routes = (List<Map<String, Object>>) contract.get("routes");
            assertTrue(routes.stream().anyMatch(r -> "/orders/{id}".equals(r.get("path"))), routes.toString());
            assertEquals(List.of("marlin", "app", "routes", "schemas", "enums", "unions"),
                contract.keySet().stream().filter(k -> !k.equals("version")).toList());
            assertFalse(ok.body().contains("\"config\""), "config keys stay out of the contract");
        }
    }

    @Test
    void turnedOnWithoutATokenStopsStartup() {
        ConfigException e = assertThrows(ConfigException.class, () -> TestApp.builder(DevTestModule.class)
            .property("marlin.client.contract.enabled", "true").start().close());
        assertTrue(e.getMessage().startsWith("marlin.client.contract.enabled is true, but marlin.client.contract.token isn't set."),
            e.getMessage());
    }
}
