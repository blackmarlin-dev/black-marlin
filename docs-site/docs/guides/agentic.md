---
title: Agentic
---

# Agentic

Black Marlin is agentic in two directions.

## Agents inside apps

`marlin add ai` adds `marlin-ai` and `ai.anthropic.*` keys.

```java
@Module(imports = {OrdersModule.class, AiModule.class}, controllers = SupportController.class,
        providers = OrderTools.class, exports = Agent.class)
public final class SupportModule {

    @Provides
    static Agent supportAgent(ChatModel model, OrderTools tools) {
        return Agent.builder()
            .model(model)
            .system("You help customers with their orders. Use the order_status tool.")
            .tools(tools)
            .maxSteps(6)
            .build();
    }

    @Provides
    static McpServer mcpServer(MarlinApp app, OrderTools tools) {
        return McpServer.builder().name("support-orders").tools(tools).build().mount(app, "/mcp");
    }
}
```

- `ChatModel`: `AnthropicChatModel` first. The model name always comes from config.
- Tools: `Tool.builder("order_status").description(...).param(...).handler(...)`, grouped in a
  `ToolSet`. `@AgentTool` marks methods now; generating the `ToolSet` from it is planned.
- `Agent` runs the tool-use loop and runs parallel tool calls on virtual threads.
- `McpServer` exposes tools to any MCP client over HTTP, optionally behind guards.
- `FakeChatModel` makes agent tests deterministic:

```java
var model = FakeChatModel.scripted(
    FakeChatModel.callTool("order_status", Map.of("orderId", id)),
    FakeChatModel.reply("Your order has shipped."));
```

See `examples/support-agent`; it runs offline with a demo model when no API key is set.

## Coding agents driving the framework

```json
{ "mcpServers": { "marlin": { "command": "marlin", "args": ["mcp"] } } }
```

`marlin mcp` offers `marlin_routes`, `marlin_topics`, `marlin_graph`, `marlin_explain`, `marlin_doctor`,
`marlin_config`, `marlin_config_check`, `marlin_contract_check`, `marlin_services`, `marlin_ts_client` and `marlin_generate`. Every inspection command also takes `--json`, and each
project's `AGENTS.md` lists its commands, conventions and modules.
