package dev.blackmarlin.ai.mcp.app;

import dev.blackmarlin.ai.mcp.McpServer;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.MarlinApp;

/** An MCP server that needs a signed-in caller, in an app with no Authenticator. */
@Module
public final class NoAuthMcpModule {

    @Provides
    static McpServer orders(MarlinApp app) {
        return McpServer.builder().name("orders").tools(McpModule.tools()).build().mount(app, "/mcp");
    }
}
