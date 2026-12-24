package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class WebhookEndpointsControllerTest {

    @Test
    void anAdminAddsAnEndpointAndSeesItsSecretOnce(TestClient client) {
        var admin = client.as(TestUser.of("ops").roles("admin"));
        var created = admin.post("/webhooks/endpoints",
            Map.of("url", "https://example.com/webhooks", "events", List.of("order.*"), "description", "Orders"));
        assertEquals(201, created.status(), created.body());
        var body = created.json(Map.class);
        assertTrue(String.valueOf(body.get("secret")).startsWith("whsec_"));
        var id = ((Map<?, ?>) body.get("endpoint")).get("id");

        List<?> endpoints = (List<?>) admin.get("/webhooks/endpoints").json();
        assertEquals(1, endpoints.size());
        assertTrue(!admin.get("/webhooks/endpoints/" + id).body().contains("whsec_"), "the secret isn't shown again");

        assertEquals(403, client.as(TestUser.of("someone")).get("/webhooks/endpoints").status());
    }
}
