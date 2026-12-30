package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.firebase.Push;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class PushTokensControllerTest {

    @Test
    void theCallerRegistersAndRemovesTheirDevicesToken(TestClient client, Push push) {
        var ada = client.as(TestUser.of("ada"));
        var added = ada.post("/me/push-tokens", Map.of("token", "test-device-token", "platform", "android"));
        assertEquals(204, added.status(), added.body());
        assertEquals("test-device-token", push.tokens().forAccount("ada").getFirst().token());

        assertEquals(404, client.as(TestUser.of("bo")).delete("/me/push-tokens?token=test-device-token").status());
        assertEquals(204, ada.delete("/me/push-tokens?token=test-device-token").status());
        assertEquals(0, push.tokens().forAccount("ada").size());
    }
}
