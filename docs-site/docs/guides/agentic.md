---
title: AI agents & MCP
---

# AI agents & MCP

Black Marlin is agentic in two directions:
1. **Agents inside your application** (`marlin-ai`): run tool-using LLM agents on virtual threads and expose tools over HTTP using the Model Context Protocol (`McpServer`).
2. **Coding agents driving your project** (`marlin mcp`): give AI coding assistants structured, metadata-backed tools to inspect routes, module graphs, config, and generate code.

## Agents inside apps (`marlin-ai`)

Add AI support to an existing project with the CLI:

```bash
marlin add ai
```

This adds `dev.blackmarlin:marlin-ai` to `build.gradle.kts` and configures `ai.anthropic.*` keys in `application.yml`.

### Defining tools and an `Agent`

A `Tool` wraps a typed parameter schema and a handler function, grouped into a `ToolSet`. An `Agent` runs the multi-step tool-use loop against a `ChatModel` and executes parallel tool calls on virtual threads:

```java
package com.example.support;

import dev.blackmarlin.ai.Agent;
import dev.blackmarlin.ai.ChatModel;
import dev.blackmarlin.ai.Tool;
import dev.blackmarlin.ai.ToolSet;
import dev.blackmarlin.ai.mcp.McpServer;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.MarlinApp;

@Module(
    imports = {OrdersModule.class, AiModule.class},
    controllers = SupportController.class,
    providers = OrderTools.class,
    exports = Agent.class
)
public final class SupportModule {

    @Provides
    static ToolSet toolSet(OrderTools orderTools) {
        return ToolSet.of(
            Tool.builder("order_status")
                .description("Look up the current status of an order by ID")
                .stringParam("orderId", "The UUID of the order", true)
                .handler(args -> orderTools.status(args.getString("orderId")))
                .build()
        );
    }

    @Provides
    static Agent supportAgent(ChatModel model, ToolSet tools) {
        return Agent.builder()
            .model(model)
            .system("You help customers with their orders. Use the order_status tool.")
            .tools(tools)
            .maxSteps(6)
            .build();
    }

    @Provides
    static McpServer mcpServer(MarlinApp app, ToolSet tools) {
        return McpServer.builder()
            .name("support-orders")
            .tools(tools)
            .build()
            .mount(app, "/mcp");
    }
}
```

### Key building blocks

| Type | Purpose |
| --- | --- |
| `ChatModel` | Model abstraction (`AnthropicChatModel` included). Model names always come from configuration—never hard-coded. |
| `Tool` & `ToolSet` | Declarative tool definitions with parameter schemas and handlers. `@AgentTool` marks tool methods; generated `ToolSet` wiring from `@AgentTool` is planned. |
| `Agent` | Orchestrates the prompt, conversation memory (`Memory` / `InMemoryMemory`), and tool-use loop up to `maxSteps`, running parallel tool calls on virtual threads. |
| `McpServer` | Exposes any `ToolSet` as an HTTP MCP endpoint (`mount(app, "/mcp")`), optionally protected by Black Marlin guards. |

### Testing agents deterministically (`FakeChatModel`)

Use `FakeChatModel.scripted(...)` to test tool-calling flows without network calls or API keys:

```java
var model = FakeChatModel.scripted(
    FakeChatModel.callTool("order_status", Map.of("orderId", id.toString())),
    FakeChatModel.reply("Your order has shipped.")
);

var agent = Agent.builder()
    .model(model)
    .tools(tools)
    .build();

AgentResult result = agent.run("Where is my order " + id + "?");
assertEquals("Your order has shipped.", result.text());
```

See `examples/support-agent` in the repository for a complete runnable example (it runs offline with a demo model when no API key is set).

## Coding agents driving the framework (`marlin mcp`)

Every project created with `marlin new` includes an `AGENTS.md` file describing its conventions and commands, and the `marlin` CLI includes an embedded MCP server:

```json
{
  "mcpServers": {
    "marlin": {
      "command": "marlin",
      "args": ["mcp"]
    }
  }
}
```

`marlin mcp` exposes structured tools backed by `marlin-metadata.json`:

| MCP Tool | Purpose |
| --- | --- |
| `marlin_routes` | List all routes, methods, parameters, and access rules |
| `marlin_graph` | Inspect the module dependency graph |
| `marlin_explain` | Explain a module, route, or provider |
| `marlin_topics` | Inspect Kafka topics and event contracts |
| `marlin_doctor` | Diagnose build, config, and wiring issues |
| `marlin_config` / `marlin_config_check` | Inspect and validate configuration keys |
| `marlin_contract_check` | Verify service/client contracts |
| `marlin_services` | Inspect registered services |
| `marlin_ts_client` | Generate the TypeScript frontend client |
| `marlin_generate` | Scaffold modules, controllers, services, and resources |
| `marlin_remove_code` | Remove code `marlin g` wrote, with its module entries; refused while other code uses it |

Every CLI inspection command also supports `--json` for scripts and CI pipelines.
