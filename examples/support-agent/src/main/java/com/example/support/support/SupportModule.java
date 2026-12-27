package com.example.support.support;

import com.example.support.ai.AiModule;
import com.example.support.auth.AuthModule;
import com.example.support.orders.OrdersModule;
import dev.blackmarlin.ai.Agent;
import dev.blackmarlin.ai.ChatModel;
import dev.blackmarlin.ai.mcp.McpServer;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.access.AccessRule;

/**
 * The support agent, served two ways: an HTTP endpoint for the app's own UI, and an MCP server at
 * {@code /mcp} so other agents (Claude, IDE assistants) can call the same tools. MCP clients
 * sign in with an API key (AuthModule), as the AGENT role.
 */
@Module(
    imports = {OrdersModule.class, AiModule.class, AuthModule.class},
    controllers = SupportController.class,
    providers = OrderTools.class,
    exports = Agent.class
)
public final class SupportModule {

    @Provides
    static Agent supportAgent(ChatModel model, OrderTools tools) {
        return Agent.builder()
            .model(model)
            .system("You help customers with their orders. Use the order_status tool; never guess an order's state.")
            .tools(tools)
            .maxSteps(6)
            .build();
    }

    @Provides
    static McpServer mcpServer(MarlinApp app, OrderTools tools) {
        return McpServer.builder()
            .name("support-orders")
            .version("0.1.0")
            .tools(tools)
            .build()
            .mount(app, "/mcp", AccessRule.authenticated().anyRole("AGENT"));
    }
}
