package dev.blackmarlin.ai.mcp;

import dev.blackmarlin.ai.Tool;
import dev.blackmarlin.ai.ToolSet;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.json.JsonException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Exposes tools to MCP clients (Claude, IDE agents, other services) over Streamable HTTP, using
 * JSON responses. Mount it on an app, optionally behind guards:
 *
 * <pre>{@code
 * McpServer.builder().name("orders").version("1.0.0").tools(orderTools).build()
 *     .mount(app, "/mcp", jwtGuard.asMiddleware());
 * }</pre>
 *
 * <p>Supports {@code initialize}, {@code ping}, {@code tools/list} and {@code tools/call}.
 * Server-sent event streams and resources/prompts are planned.
 */
public final class McpServer {

    static final List<String> PROTOCOL_VERSIONS = List.of("2025-06-18", "2025-03-26");

    private final String name;
    private final String version;
    private final Map<String, Tool> tools;

    private McpServer(Builder b) {
        this.name = b.name;
        this.version = b.version;
        this.tools = Map.copyOf(b.tools);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Registers POST (JSON-RPC) and GET (405: no SSE stream yet) on the path. */
    public McpServer mount(MarlinApp app, String path, Middleware... guards) {
        app.route(HttpMethod.POST, path, List.of(guards), this::handle, "marlin-ai#mcp:" + name);
        app.route(HttpMethod.GET, path, List.of(guards), ctx -> {
            throw new HttpStatusException(405, "This MCP server doesn't offer an SSE stream; POST JSON-RPC requests.");
        }, "marlin-ai#mcp-get:" + name);
        return this;
    }

    @SuppressWarnings("unchecked")
    void handle(Context ctx) {
        Map<String, Object> request;
        try {
            request = (Map<String, Object>) Json.parse(ctx.bodyText());
        } catch (JsonException | ClassCastException e) {
            ctx.json(error(null, -32700, "Parse error"));
            return;
        }
        Object id = request.get("id");
        String method = String.valueOf(request.get("method"));
        Map<String, Object> params = request.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
        if (id == null) {
            // A notification, such as notifications/initialized: accept it without a body.
            ctx.status(202);
            return;
        }
        ctx.json(switch (method) {
            case "initialize" -> result(id, initialize(params));
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", listTools()));
            case "tools/call" -> callTool(id, params);
            default -> error(id, -32601, "Method not found: " + method);
        });
    }

    private Map<String, Object> initialize(Map<String, Object> params) {
        Object requested = params.get("protocolVersion");
        String protocol = requested instanceof String r && PROTOCOL_VERSIONS.contains(r) ? r : PROTOCOL_VERSIONS.getFirst();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", protocol);
        out.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        out.put("serverInfo", Map.of("name", name, "version", version));
        return out;
    }

    private List<Object> listTools() {
        List<Object> out = new ArrayList<>();
        for (Tool tool : tools.values()) {
            out.add(Map.of("name", tool.name(), "description", tool.spec().description(),
                "inputSchema", tool.spec().inputSchema()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> callTool(Object id, Map<String, Object> params) {
        String toolName = String.valueOf(params.get("name"));
        Tool tool = tools.get(toolName);
        if (tool == null) {
            return error(id, -32602, "Unknown tool: " + toolName);
        }
        Map<String, Object> arguments = params.get("arguments") instanceof Map<?, ?> a ? (Map<String, Object>) a : Map.of();
        try {
            Object value = tool.handler().call(arguments);
            String text = value instanceof String s ? s : Json.writeOutgoing(value);
            return result(id, Map.of("content", List.of(Map.of("type", "text", "text", text)), "isError", false));
        } catch (Exception e) {
            return result(id, Map.of("content", List.of(Map.of("type", "text", "text", "Error: " + e.getMessage())),
                "isError", true));
        }
    }

    private static Map<String, Object> result(Object id, Object result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    private static Map<String, Object> error(Object id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message));
        return out;
    }

    /** Fluent builder. */
    public static final class Builder {
        private String name = "marlin-app";
        private String version = "0.1.0";
        private final Map<String, Tool> tools = new LinkedHashMap<>();

        public Builder name(String serverName) {
            this.name = serverName;
            return this;
        }

        public Builder version(String serverVersion) {
            this.version = serverVersion;
            return this;
        }

        public Builder tools(Tool... add) {
            for (Tool tool : add) {
                tools.put(tool.name(), tool);
            }
            return this;
        }

        public Builder tools(ToolSet set) {
            return tools(set.tools().toArray(Tool[]::new));
        }

        public McpServer build() {
            if (tools.isEmpty()) {
                throw new IllegalStateException("McpServer " + name + " has no tools to expose.");
            }
            return new McpServer(this);
        }
    }
}
