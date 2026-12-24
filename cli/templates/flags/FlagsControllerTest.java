package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class FlagsControllerTest {

    @Test
    void anAdminTurnsAFlagOnAndClientsSeeIt(TestClient client) {
        var admin = client.as(TestUser.of("ops").roles("admin"));
        var set = admin.put("/flags/new-checkout", Map.of("roles", java.util.List.of("beta")));
        assertEquals(200, set.status(), set.body());

        assertEquals(false, client.get("/flags").json(Map.class).get("new-checkout"));
        assertEquals(true, client.as(TestUser.of("ada").roles("beta")).get("/flags").json(Map.class).get("new-checkout"));
        assertEquals(403, client.as(TestUser.of("ada")).put("/flags/new-checkout", Map.of("everyone", true)).status());
    }
}
