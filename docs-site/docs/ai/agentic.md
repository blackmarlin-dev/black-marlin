---
title: AI agents, tool calling and MCP servers
---

# AI agents, tool calling and MCP servers

marlin-ai runs LLM agents inside your app. An agent answers a question by calling tools you
write, such as looking up an order, and the same tools can be served to other agents (Claude,
IDE assistants, other services) over the Model Context Protocol.

- **A `ChatModel`** talks to the model. `AnthropicChatModel` comes with the module, using only
  the JDK's HTTP client; the model's name is always configuration.
- **A `Tool`** has a name, a description, typed parameters and a handler: plain Java that runs
  when the model asks for it.
- **An `Agent`** runs the loop: it sends the conversation to the model, runs the tools it asks
  for (in parallel, on virtual threads), sends back the results, and repeats until the model
  answers or the step limit is reached.
- **An `McpServer`** serves a set of tools over HTTP, for other agents to call.

Use it when an answer needs your app's data or actions. For a fixed flow, call your services
directly: an agent costs tokens and time on every question.

To let coding agents work on your project, see [Coding agents](coding-agents.md) instead.

## Quick start

```bash
marlin add ai
```

It adds marlin-ai, and `ai.anthropic.api-key` and `ai.anthropic.model` to `application.yml`,
read from `ANTHROPIC_API_KEY` and `ANTHROPIC_MODEL` in `.env`. It also writes `ai/AiModule`,
which provides the model, and imports it in `AppModule`:

```java
@Module(exports = ChatModel.class)
public final class AiModule {

    @Provides
    static ChatModel chatModel(Config config) {
        return AnthropicChatModel.builder()
            .apiKey(config.require("ai.anthropic.api-key"))
            .model(config.require("ai.anthropic.model"))
            .build();
    }
}
```

Set both variables in `.env` before the app starts. Tests start without them: `marlin add ai`
gives `application-test.yml` placeholder values, and a test replaces `ChatModel` with a
[`FakeChatModel`](#testing).

The rest of this page builds the support agent in `examples/support-agent`, which runs offline
with a scripted model when no key is set:

```bash
./gradlew :examples:support-agent:run --args="--profile=dev"
curl -X POST localhost:6275/support/ask -H 'Content-Type: application/json' \
  -d '{"question":"Where is order 5b1f6c2e-0d4a-4f8e-9c1b-7a2d3e4f5a60?"}'
```

```text
{"answer":"Here's the latest on your order: {\"id\":
\"5b1f6c2e-0d4a-4f8e-9c1b-7a2d3e4f5a60\",\"customer\":\"Ada\",\"status\":
\"SHIPPED\",\"carrier\":\"DHL\"}","steps":2,"toolsUsed":["order_status"]}
```

The demo model replies with the tool's result as it is; a real model writes a sentence from it.

## Tools

A provider that implements `ToolSet` lists its tools. Each handler gets the model's arguments
as a map, and returns a String or any value Marlin can write as JSON:

```java
@Injectable
public class OrderTools implements ToolSet {

    private final OrdersService orders;

    public OrderTools(OrdersService orders) {
        this.orders = orders;
    }

    @Override
    public List<Tool> tools() {
        return List.of(Tool.builder("order_status")
            .description("Look up an order's status and carrier by its ID")
            .param("orderId", "string", "The order's UUID", true)
            .handler(args -> {
                var id = UUID.fromString((String) args.get("orderId"));
                return orders.find(id);
            })
            .build());
    }
}
```

- `param(name, type, description, required)` takes a JSON Schema type: `string`, `number`,
  `integer`, `boolean`, `object` or `array`.
- **A handler that throws** doesn't stop the agent: the model gets `Error: <message>` as the
  tool's result and can try again or explain. The log has the stack trace.
- The description is what the model reads to choose a tool, so say what it does and when.
- Results are written with the app's JSON settings, so [masked fields](../security/masking.md)
  stay masked.

`@AgentTool` on a method marks it as a tool. Generating `tools()` from those methods is planned;
until then, write `tools()` as above.

## Agents

```java
@Provides
static Agent supportAgent(ChatModel model, OrderTools tools) {
    return Agent.builder()
        .model(model)
        .system("You help customers with their orders. Use the order_status "
            + "tool; never guess an order's state.")
        .tools(tools)
        .maxSteps(6)
        .build();
}
```

`agent.run(question)` returns an `AgentResult`: the answer's `text()`, the `steps()` it took, the
`toolCalls()` it made, the token `usage()` and the whole `transcript()`. `run(conversationId,
question)` continues a conversation: the agent loads and saves it through its `Memory`, which
keeps conversations in memory unless you give it another with `.memory(...)`.

A controller serves the agent like any other provider:

```java
@Post("/ask")
public AskResponse ask(@Body AskRequest request) {
    var result = agent.run(request.conversationId(), request.question());
    var tools = result.toolCalls().stream()
        .map(Part.ToolCall::name).distinct().toList();
    return new AskResponse(result.text(), result.steps(), tools);
}
```

Every question costs tokens, so put the route behind `@Authenticated` and a
[rate limit](../overview/interceptors.md#rate-limits).

## MCP servers

`McpServer` serves tools to MCP clients over Streamable HTTP, with JSON responses. It answers
`initialize`, `ping`, `tools/list` and `tools/call`; server-sent event streams, resources and
prompts are planned.

Like a route, it denies by default. `mount(app, path)` needs a signed-in caller, as
`@Authenticated` does, and an `AccessRule` asks for more, as `@Roles` and `@Permission` do:

```java
@Provides
static McpServer mcpServer(MarlinApp app, OrderTools tools) {
    return McpServer.builder()
        .name("support-orders")
        .version("0.1.0")
        .tools(tools)
        .build()
        .mount(app, "/mcp", AccessRule.authenticated().anyRole("AGENT"));
}
```

MCP clients are usually other programs, so the example signs them in with an
[API key](../security/sign-in.md#api-keys), as the `AGENT` role:

```java
@Provides
static ApiKeyAuthenticator apiKeys(Config config) {
    return ApiKeyAuthenticator.builder()
        .key(config.require("support.mcp-key-hash"),
            Principal.of("mcp-client", "AGENT"))
        .build();
}
```

Users who sign in with a JWT or a session reach the server the same way, if the rule allows
them. `mountPublic(app, path, guards...)` skips the access check, like `@Public`: only the
[guards](../overview/guards.md) you pass stand in front of the tools, and without one anyone who
reaches the path can call every tool.

A client lists the tools, then calls one. The example's `application.yml` accepts a demo key
until you set `MCP_KEY_HASH`:

```bash
curl -X POST localhost:6275/mcp \
  -H 'X-Api-Key: demo-mcp-key-for-this-example-only' \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```

```text
{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"order_status","inputSchema":
{"type":"object","properties":{"orderId":{"type":"string","description":
"The order's UUID"}},"required":["orderId"]},"description":"Look up an order's
status and carrier by its ID"}]}}
```

## Configuration

| Setting | Default | What it does |
| --- | --- | --- |
| `ai.anthropic.api-key` | `${ANTHROPIC_API_KEY:}` | The API key, from `.env` or the environment |
| `ai.anthropic.model` | `${ANTHROPIC_MODEL:}` | The model's name, from Anthropic's model list |
| `Agent.builder().maxSteps(n)` | 8 | Model calls before the agent gives up |
| `Agent.builder().maxTokens(n)` | 1024 | The longest reply the model may write per step |
| `AnthropicChatModel.builder().timeout(d)` | 120 seconds | How long one model call may take |
| `AnthropicChatModel.builder().baseUrl(u)` | `https://api.anthropic.com` | Another endpoint, such as a proxy |

Another provider is a class that implements `ChatModel`'s one method,
`ChatResponse chat(ChatRequest request)`.

## Testing

`FakeChatModel` replies from a script, never the network, and records every request, so a test
checks the agent's behaviour without a key or tokens:

```java
@Test
void looksUpTheOrderBeforeAnswering() {
    var id = OrdersService.SAMPLE_ID.toString();
    var model = FakeChatModel.scripted(
        FakeChatModel.callTool("order_status", Map.of("orderId", id)),
        FakeChatModel.reply("Your order has shipped with DHL."));
    var tools = new OrderTools(new OrdersService());
    var agent = SupportModule.supportAgent(model, tools);

    var result = agent.run("Where is my order " + id + "?");

    assertEquals("Your order has shipped with DHL.", result.text());
    assertEquals(2, result.steps());
    var sent = model.requests().get(1).lastMessage().parts().getFirst();
    var toolResult = assertInstanceOf(Part.ToolResult.class, sent);
    assertTrue(toolResult.content().contains("SHIPPED"));
}
```

`FakeChatModel.of(request -> ...)` answers from a function instead, for replies that depend on
what the agent sent.

## Coming from Spring AI or NestJS

| Spring AI | NestJS (Vercel AI SDK, LangChain.js) | Black Marlin |
| --- | --- | --- |
| `ChatClient` with a model starter | `generateText` with a provider package | `ChatModel`, such as `AnthropicChatModel` |
| `@Tool` methods | `tool({ parameters, execute })` | `Tool.builder(...)` in a `ToolSet` |
| The tool loop inside `ChatClient` | `maxSteps` on `generateText` | `Agent`, with `maxSteps` |
| `ChatMemory` | Your own store | `Memory`, in memory by default |
| The MCP server starter | `@modelcontextprotocol/sdk` | `McpServer.mount(app, path, rule)` |

## When it fails

**No model name** stops the app at startup, and a missing key does the same:

```text
Couldn't start: Missing required config key 'ai.anthropic.model'. Set
ANTHROPIC_MODEL in the environment or .env: application.yml reads the key from
${ANTHROPIC_MODEL}.
```

**An MCP server in an app nobody can sign in to** stops it too, since every call would get 401:

```text
Couldn't start: marlin-ai#mcp:orders needs a signed-in caller, but no
Authenticator is provided, so every call would get 401. Provide one, for
example JwtAuthenticator from marlin-security (`marlin add security`), or
serve it with McpServer.mountPublic(app, path, guards), behind a guard such as
an API key.
```

**An MCP client without a key** gets 401, and one with an unknown key gets "Invalid X-Api-Key.":

```text
{"type":"about:blank","title":"Unauthorized","status":401,"detail":"Sign in
first: send an X-Api-Key header."}
```

**The agent runs out of steps:** `run` throws `AiException`, "The agent stopped after 6 steps
without a final answer. Raise maxSteps or simplify the task." Often a tool's description is
unclear, so the model keeps calling it.

**An MCP client calls a tool that isn't there:**

```text
{"jsonrpc":"2.0","id":3,"error":{"code":-32602,"message":
"Unknown tool: refund_order"}}
```

**A tool fails**, such as on an argument it can't read. The client gets the error as the
tool's result, and the app logs it with the stack trace:

```text
{"jsonrpc":"2.0","id":4,"result":{"isError":true,"content":[{"type":"text",
"text":"Error: Invalid UUID string: not-a-uuid"}]}}
```

## Related pages

- [Coding agents](coding-agents.md): `marlin mcp` and `AGENTS.md`
- [Sign-in](../security/sign-in.md#api-keys): API keys for MCP clients
- [Guards](../overview/guards.md): checks of your own in front of `mountPublic`
- [Masking](../security/masking.md): what tool results hide
- [Rate limiting](../overview/interceptors.md#rate-limits): limiting the questions each caller asks
