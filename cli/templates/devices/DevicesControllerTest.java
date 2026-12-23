package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class DevicesControllerTest {

    @Test
    void signingInRecordsTheDeviceAndItsOwnerSeesIt(TestClient client) {
        client.post("/auth/register", Map.of("email", "dee@example.com", "password", "correct horse battery"));
        // The TypeScript client sends a random key per device; tests send one by hand.
        var laptop = client.withHeader("X-Device-Id", "test-device-key-0123456789");
        var tokens = laptop.post("/auth/sign-in", Map.of("email", "dee@example.com", "password", "correct horse battery"))
            .json(Map.class);
        var me = laptop.withHeader("Authorization", "Bearer " + tokens.get("accessToken"));

        List<?> devices = (List<?>) me.get("/me/devices").json();
        assertEquals(1, devices.size());
        var device = (Map<?, ?>) devices.getFirst();
        assertEquals(true, device.get("current"));

        var renamed = me.send("PATCH", "/me/devices/" + device.get("id"), Map.of("name", "Work laptop"));
        assertEquals("Work laptop", renamed.json(Map.class).get("name"));
    }
}
