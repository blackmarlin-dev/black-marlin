package dev.blackmarlin.money;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.money.app.MoneyTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** An app with Money in its bodies: validation, 400s naming the field, config and OpenAPI. */
class MoneyAppTest {

    @Test
    void moneyTravelsAsStringAmounts() {
        try (TestApp app = TestApp.builder(MoneyTestModule.class).start()) {
            assertEquals(Map.of("parts", List.of(Map.of("amount", "33.34", "currency", "NGN"),
                Map.of("amount", "33.33", "currency", "NGN"), Map.of("amount", "33.33", "currency", "NGN")),
                "currency", "NGN"), app.client().get("/wallets/split").json(Map.class));
            TestResponse deposit = app.client().post("/wallets/deposits", Map.of("amount", "1250"));
            assertEquals(200, deposit.status(), deposit.body());
            assertEquals("{\"amount\":{\"amount\":\"1250.00\",\"currency\":\"NGN\"}}", deposit.body());
        }
    }

    @Test
    void moneyChecksAnswer400NamingTheField() {
        try (TestApp app = TestApp.builder(MoneyTestModule.class).start()) {
            assertEquals(List.of(Map.of("field", "amount", "message", "must be greater than 0")),
                errors(app.client().post("/wallets/deposits", Map.of("amount", "0"))));
            assertEquals(List.of(Map.of("field", "amount", "message", "must be at least NGN 1.00")),
                errors(app.client().post("/wallets/transfers", Map.of("amount", Map.of("amount", "0.50", "currency", "NGN")))));
            assertEquals(List.of(Map.of("field", "amount", "message", "must be at most USD 5000000.00")),
                errors(app.client().post("/wallets/transfers", Map.of("amount", Map.of("amount", "6000000", "currency", "USD")))));
            assertEquals(List.of(Map.of("field", "amount", "message", "must be in NGN or USD; got GHS")),
                errors(app.client().post("/wallets/transfers", Map.of("amount", Map.of("amount", "10", "currency", "GHS")))));
            assertEquals(List.of(Map.of("field", "amount", "message", "is required")),
                errors(app.client().post("/wallets/transfers", Map.of())));
            TestResponse decimals = app.client().post("/wallets/transfers", Map.of("amount", Map.of("amount", "1.005", "currency", "NGN")));
            assertEquals(400, decimals.status());
            assertTrue(decimals.body().contains("amount: amount 1.005 has 3 decimals, but NGN has 2"), decimals.body());
            TestResponse other = app.client().post("/wallets/deposits", Map.of("amount", Map.of("amount", "1", "currency", "USD")));
            assertEquals(400, other.status());
            assertTrue(other.body().contains("amount: currency must be NGN, the currency this field takes; got USD"), other.body());
        }
    }

    @Test
    void configDeclaresCurrenciesAndChoosesMinorUnits() {
        try (TestApp app = TestApp.builder(MoneyTestModule.class).property("marlin.money.json", "minor-units")
            .property("marlin.money.currencies.POINTS.scale", "0").property("marlin.money.currencies.POINTS.name", "Points").start()) {
            assertEquals("{\"amount\":{\"amount\":125000,\"currency\":\"NGN\"}}",
                app.client().post("/wallets/deposits", Map.of("amount", 125000)).body());
            assertEquals("Points", Currency.of("POINTS").name());
        } finally {
            MoneyJson.mode(MoneyJson.Mode.DECIMAL_STRING);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void openApiShowsMoneyAndTheCurrenciesAFieldTakes() {
        try (TestApp app = TestApp.builder(MoneyTestModule.class).property("marlin.openapi.enabled", "true").start()) {
            Map<String, Object> spec = app.client().get("/openapi.json").json(Map.class);
            Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) spec.get("components")).get("schemas");
            Map<String, Object> money = (Map<String, Object>) schemas.get("Money");
            assertEquals(List.of("amount", "currency"), money.get("required"));
            assertEquals("string", ((Map<String, Object>) ((Map<String, Object>) money.get("properties")).get("amount")).get("type"));
            Map<String, Object> transfer = (Map<String, Object>) ((Map<String, Object>) schemas.get("Transfer")).get("properties");
            assertEquals(Map.of("allOf", List.of(Map.of("$ref", "#/components/schemas/Money"),
                Map.of("properties", Map.of("currency", Map.of("enum", List.of("NGN", "USD")))))), transfer.get("amount"));
            assertEquals(Map.of("$ref", "#/components/schemas/Money"), transfer.get("fee"));
            Map<String, Object> split = (Map<String, Object>) ((Map<String, Object>) schemas.get("Split")).get("properties");
            assertEquals("string", ((Map<String, Object>) split.get("currency")).get("type"));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> errors(TestResponse response) {
        assertEquals(400, response.status(), response.body());
        return (List<Map<String, Object>>) response.json(Map.class).get("errors");
    }
}
