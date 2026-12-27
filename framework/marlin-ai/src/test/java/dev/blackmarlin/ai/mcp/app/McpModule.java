package dev.blackmarlin.ai.mcp.app;

import dev.blackmarlin.ai.Tool;
import dev.blackmarlin.ai.ToolSet;
import dev.blackmarlin.ai.mcp.McpServer;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Middleware;
import java.util.List;

/** Three MCP servers: for signed-in callers, for the SUPPORT role, and public behind an API key. */
@Module
public final class McpModule {

    public static final String KEY = "test-only-mcp-key";

    static ToolSet tools() {
        return () -> List.of(Tool.builder("order_status")
            .description("The status of an order")
            .param("orderId", "string", "The order's ID", true)
            .handler(args -> "SHIPPED " + args.get("orderId"))
            .build());
    }

    /** The three servers; one type is provided once, so they travel together. */
    public record Servers(McpServer signedIn, McpServer support, McpServer withKey) {
    }

    @Provides
    static Servers servers(MarlinApp app) {
        Middleware key = (ctx, next) -> {
            if (!ctx.header("X-Api-Key").filter(KEY::equals).isPresent()) {
                throw new HttpStatusException(401, "Send the X-Api-Key header.");
            }
            next.run();
        };
        return new Servers(
            McpServer.builder().name("signed-in").tools(tools()).build().mount(app, "/mcp"),
            McpServer.builder().name("support").tools(tools()).build()
                .mount(app, "/mcp/support", AccessRule.authenticated().anyRole("SUPPORT")),
            McpServer.builder().name("with-key").tools(tools()).build().mountPublic(app, "/mcp/key", key));
    }
}
