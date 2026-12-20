package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.tests.data.app.DataTestModule;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** The Dev UI's Data section: the entities and repositories the processor described (ADR 0042). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
class DevUiDataTest {

    @Nested
    @MarlinTest(value = DataTestModule.class, properties = "marlin.dev.enabled=true")
    class On {

        @Test
        @SuppressWarnings("unchecked")
        void theDataSectionListsEntitiesAndTheSqlOfEachRepositoryMethod(TestClient client) {
            Map<String, Object> catalog = (Map<String, Object>) client.get("/_marlin/api/data").json();
            assertNull(catalog.get("schema"), "these tests build without a db/schema.json");
            Map<String, Object> order = named((List<Object>) catalog.get("entities"), "Order");
            assertEquals("orders", order.get("table"));
            List<Map<String, Object>> declared = (List<Map<String, Object>>) order.get("declaredIndexes");
            assertTrue(declared.stream().anyMatch(d -> d.get("name").equals("orders_reference_key")), declared.toString());

            Map<String, Object> orders = named((List<Object>) catalog.get("repositories"), "Orders");
            Map<String, Object> method = ((List<Map<String, Object>>) orders.get("methods")).stream()
                .filter(m -> m.get("signature").equals("Optional<Order> findByReference(String reference)")).findFirst().orElseThrow();
            Map<String, Object> statements = (Map<String, Object>) orders.get("statements");
            String sql = (String) statements.get(((List<String>) method.get("statements")).getFirst());
            assertTrue(sql.contains("from orders where reference = ?"), sql);
        }
    }

    @Nested
    @MarlinTest(value = DataTestModule.class, properties = {"marlin.dev.enabled=true", "marlin.dev.data.enabled=false"})
    class Off {

        @Test
        void itsSwitchRemovesTheRouteAndLeavesTheDevUi(TestClient client) {
            assertEquals(404, client.get("/_marlin/api/data").status());
            assertEquals(200, client.get("/_marlin/api/queries").status());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> named(List<Object> items, String name) {
        return items.stream().map(i -> (Map<String, Object>) i).filter(i -> name.equals(i.get("name"))).findFirst()
            .orElseThrow(() -> new AssertionError("no " + name + " in " + items));
    }
}
