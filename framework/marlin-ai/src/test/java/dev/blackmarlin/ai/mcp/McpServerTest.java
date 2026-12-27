package dev.blackmarlin.ai.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.ai.mcp.app.McpModule;
import dev.blackmarlin.ai.mcp.app.NoAuthMcpModule;
import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** An MCP server denies by default, like a route: mount needs a signed-in caller, mountPublic doesn't. */
@MarlinTest(McpModule.class)
class McpServerTest {

    private static final Map<String, Object> CALL = Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call",
        "params", Map.of("name", "order_status", "arguments", Map.of("orderId", "42")));

    @Test
    void mountNeedsASignedInCaller(TestClient client) {
        assertEquals(401, client.post("/mcp", CALL).status());
        TestResponse signedIn = client.as(TestUser.of("ada")).post("/mcp", CALL);
        assertEquals(200, signedIn.status(), signedIn.body());
        assertTrue(signedIn.body().contains("SHIPPED 42"), signedIn.body());
    }

    @Test
    void aRuleAddsRolesOrPermissions(TestClient client) {
        assertEquals(401, client.post("/mcp/support", CALL).status());
        TestResponse noRole = client.as(TestUser.of("ada")).post("/mcp/support", CALL);
        assertEquals(403, noRole.status());
        assertTrue(noRole.body().contains("This route needs role SUPPORT."), noRole.body());
        assertEquals(200, client.as(TestUser.of("ada").roles("SUPPORT")).post("/mcp/support", CALL).status());
    }

    @Test
    void mountPublicLeavesItToTheGuards(TestClient client) {
        assertEquals(401, client.post("/mcp/key", CALL).status());
        TestResponse withKey = client.withHeader("X-Api-Key", McpModule.KEY).post("/mcp/key", CALL);
        assertEquals(200, withKey.status(), withKey.body());
        assertTrue(withKey.body().contains("SHIPPED 42"), withKey.body());
    }

    @Test
    void anAppWithoutAnAuthenticatorDoesntStartAndSaysHowToOpenTheServer() {
        var app = Marlin.create(NoAuthMcpModule.class, "--marlin.server.port=0", "--marlin.server.host=127.0.0.1");
        IllegalStateException e = assertThrows(IllegalStateException.class, app::listen);
        assertEquals("marlin-ai#mcp:orders needs a signed-in caller, but no Authenticator is provided, so every call"
            + " would get 401. Provide one, for example JwtAuthenticator from marlin-security (`marlin add security`), or"
            + " serve it with McpServer.mountPublic(app, path, guards), behind a guard such as an API key.", e.getMessage());
    }
}
