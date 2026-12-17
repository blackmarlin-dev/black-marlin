package {{basePkg}}.accounts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class AccountsControllerTest {

    @Test
    void registersSignsInAndRefreshes(TestClient client) {
        var registered = client.post("/auth/register", Map.of("email", "ada@example.com", "password", "correct horse battery"));
        assertEquals(201, registered.status(), registered.body());

        var signedIn = client.post("/auth/sign-in", Map.of("email", "ada@example.com", "password", "correct horse battery"));
        assertEquals(200, signedIn.status(), signedIn.body());
        var tokens = signedIn.json(Map.class);
        var me = client.withHeader("Authorization", "Bearer " + tokens.get("accessToken")).get("/auth/me");
        assertEquals("ada@example.com", me.json(Map.class).get("email"));

        assertEquals(200, client.post("/auth/refresh", Map.of("refreshToken", tokens.get("refreshToken"))).status());
        // The replaced refresh token no longer works.
        assertEquals(401, client.post("/auth/refresh", Map.of("refreshToken", tokens.get("refreshToken"))).status());
    }

    @Test
    void aWrongPasswordIs401(TestClient client) {
        client.post("/auth/register", Map.of("email", "bob@example.com", "password", "correct horse battery"));
        assertEquals(401, client.post("/auth/sign-in", Map.of("email", "bob@example.com", "password", "wrong password")).status());
    }
}
