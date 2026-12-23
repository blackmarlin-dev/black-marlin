package dev.blackmarlin.tests.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.tests.mongo.app.MongoTestModule;
import dev.blackmarlin.tests.mongo.app.Order;
import dev.blackmarlin.tests.mongo.app.Orders;
import dev.blackmarlin.tests.mongo.app.Patient;
import dev.blackmarlin.tests.mongo.app.Patients;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** The Dev UI's Documents section (ADR 0047 M3): the build's catalog and a read-only browser, dev profile only. */
@EnabledIf("dev.blackmarlin.tests.mongo.Docker#available")
@SuppressWarnings("unchecked")
class DevUiDocumentsTest {

    static Map<String, Object> find(TestClient client, Map<String, Object> body, int status) {
        TestResponse response = client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/mongo/find", body);
        assertEquals(status, response.status(), response.body());
        return (Map<String, Object>) response.json();
    }

    @Nested
    @MarlinTest(value = MongoTestModule.class, profiles = "dev", properties = "marlin.dev.documents.max-documents=2")
    class InDev {

        @Test
        void theCatalogDescribesDocumentsAndRepositoriesFromTheBuild(TestClient client) {
            Map<String, Object> catalog = (Map<String, Object>) client.get("/_marlin/api/mongo").json();
            List<Map<String, Object>> documents = (List<Map<String, Object>>) catalog.get("documents");
            Map<String, Object> orders = documents.stream().filter(d -> "orders".equals(d.get("collection"))).findFirst().orElseThrow();
            assertTrue(String.valueOf(orders.get("indexes")).contains("status_created"), orders.toString());
            assertTrue(String.valueOf(orders.get("fields")).contains("postal_code") || String.valueOf(orders.get("fields")).contains("shipping"),
                orders.toString());
            List<Map<String, Object>> repositories = (List<Map<String, Object>>) catalog.get("repositories");
            Map<String, Object> repository = repositories.stream().filter(r -> "Orders".equals(r.get("name"))).findFirst().orElseThrow();
            assertTrue(String.valueOf(repository.get("methods")).contains("{\"email\": ?0}"), repository.toString());
            assertEquals(Map.of("maxDocuments", 2L, "timeoutMs", 5000L), catalog.get("browser"));
        }

        @Test
        void theBrowserPagesAFilterOnADeclaredCollection(TestClient client, Orders orders, Mongo mongo) {
            mongo.database().getCollection("orders").deleteMany(new Document());
            for (String email : List.of("a@example.com", "b@example.com", "c@example.com")) {
                orders.insert(new Order(null, email, Order.State.OPEN, Instant.now(), null, List.of()));
            }
            orders.insert(new Order(null, "closed@example.com", Order.State.CLOSED, Instant.now(), null, List.of()));

            Map<String, Object> first = find(client, Map.of("collection", "orders", "filter", "{\"status\": \"OPEN\"}",
                "sort", "{\"email\": 1}"), 200);
            List<String> page = (List<String>) first.get("documents");
            assertEquals(2, page.size(), "max-documents caps the page");
            assertTrue(page.getFirst().contains("a@example.com"), page.toString());
            assertEquals(true, first.get("more"));
            assertEquals(3L, first.get("total"));

            Map<String, Object> second = find(client, Map.of("collection", "orders", "filter", "{\"status\": \"OPEN\"}",
                "sort", "{\"email\": 1}", "skip", 2), 200);
            assertEquals(1, ((List<?>) second.get("documents")).size());
            assertEquals(false, second.get("more"));
        }

        @Test
        void encryptedFieldsAreMarkedAndBrowsedAsStored(TestClient client, Patients patients, Mongo mongo) {
            Map<String, Object> catalog = (Map<String, Object>) client.get("/_marlin/api/mongo").json();
            Map<String, Object> patient = ((List<Map<String, Object>>) catalog.get("documents")).stream()
                .filter(d -> "patients".equals(d.get("collection"))).findFirst().orElseThrow();
            String fields = String.valueOf(patient.get("fields"));
            assertTrue(fields.contains("nationalId") && fields.contains("searchable") && fields.contains("encrypted"), fields);

            mongo.database().getCollection("patients").deleteMany(new Document());
            patients.insert(new Patient(null, "Ada", "NG-1001", null));
            String shown = String.valueOf(find(client, Map.of("collection", "patients"), 200).get("documents"));
            assertTrue(shown.contains("Ada") && shown.contains("nationalId_idx"), shown);
            assertFalse(shown.contains("NG-1001"), "the browser never shows the plain value: " + shown);
        }

        @Test
        void theBrowserRefusesJavaScriptUndeclaredCollectionsAndCallsWithoutTheHeader(TestClient client) {
            Map<String, Object> script = find(client, Map.of("collection", "orders", "filter", "{\"$where\": \"sleep(100) || true\"}"), 400);
            assertTrue(String.valueOf(script.get("detail")).contains("$where runs JavaScript on the server"), script.toString());
            Map<String, Object> nested = find(client, Map.of("collection", "orders",
                "filter", "{\"$expr\": {\"$function\": {\"body\": \"x\", \"args\": [], \"lang\": \"js\"}}}"), 400);
            assertTrue(String.valueOf(nested.get("detail")).contains("$function"), nested.toString());
            Map<String, Object> other = find(client, Map.of("collection", "marlin_migrations"), 400);
            assertTrue(String.valueOf(other.get("detail")).contains("orders"), other.toString());
            Map<String, Object> broken = find(client, Map.of("collection", "orders", "filter", "{status: "), 400);
            assertTrue(String.valueOf(broken.get("detail")).contains("isn't a JSON object"), broken.toString());

            assertEquals(403, client.post("/_marlin/api/mongo/find", Map.of("collection", "orders")).status());
        }

        @Test
        void collectionsShowWhatMongoDbHasBuilt(TestClient client) {
            Map<String, Object> answer = (Map<String, Object>) client.get("/_marlin/api/mongo/collections").json();
            Map<String, Object> orders = ((List<Map<String, Object>>) answer.get("collections")).stream()
                .filter(c -> "orders".equals(c.get("collection"))).findFirst().orElseThrow();
            assertEquals(true, orders.get("exists"));
            assertNotNull(orders.get("estimatedCount"));
            assertTrue(String.valueOf(orders.get("indexes")).contains("status_created"), orders.toString());
        }
    }

    @Test
    void theBrowserSwitchedOnOutsideDevStopsTheApp(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.createDirectories(dir.resolve("config"));
        java.nio.file.Files.writeString(dir.resolve("config/application-prod.yml"), "app:\n  name: shop\n");
        var config = dev.blackmarlin.core.config.Config.load(dir, new String[] {"--profile=prod", "--marlin.dev.documents.enabled=true"},
            Map.of(), DevUiDocumentsTest.class.getClassLoader());
        var refused = org.junit.jupiter.api.Assertions.assertThrows(dev.blackmarlin.core.config.ConfigException.class,
            () -> dev.blackmarlin.mongo.MongoDevFeature.browserEnabled(config, false));
        assertEquals("marlin.dev.documents.enabled is on in the prod profile. The MongoDB document browser only runs in dev;"
            + " remove the key or set it to false.", refused.getMessage());
    }

    @Nested
    @MarlinTest(MongoTestModule.class)
    class OutsideDev {

        @Test
        void theSectionAndBrowserAreAbsent(TestClient client) {
            assertEquals(404, client.get("/_marlin/api/mongo").status());
            assertFalse(client.post("/_marlin/api/mongo/find", Map.of()).status() == 200);
        }
    }
}
