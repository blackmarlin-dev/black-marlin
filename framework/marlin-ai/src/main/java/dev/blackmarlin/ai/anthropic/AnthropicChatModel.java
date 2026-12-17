package dev.blackmarlin.ai.anthropic;

import dev.blackmarlin.ai.AiException;
import dev.blackmarlin.ai.ChatModel;
import dev.blackmarlin.ai.ChatRequest;
import dev.blackmarlin.ai.ChatResponse;
import dev.blackmarlin.ai.Message;
import dev.blackmarlin.ai.Part;
import dev.blackmarlin.ai.Role;
import dev.blackmarlin.ai.StopReason;
import dev.blackmarlin.ai.ToolSpec;
import dev.blackmarlin.ai.Usage;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link ChatModel} for the Anthropic Messages API, using only the JDK HTTP client.
 *
 * <pre>{@code
 * ChatModel model = AnthropicChatModel.builder()
 *     .apiKey(config.require("ai.anthropic.api-key"))   // e.g. ${ANTHROPIC_API_KEY} in application.yml
 *     .model(config.require("ai.anthropic.model"))
 *     .build();
 * }</pre>
 *
 * <p>The model name is always configured, never hard-coded, so upgrading models is a config change.
 */
public final class AnthropicChatModel implements ChatModel {

    private static final String API_VERSION = "2023-06-01";

    private final String apiKey;
    private final String model;
    private final URI endpoint;
    private final Duration timeout;
    private final HttpClient http;

    private AnthropicChatModel(Builder b) {
        this.apiKey = b.apiKey;
        this.model = b.model;
        this.endpoint = URI.create(b.baseUrl.replaceAll("/+$", "") + "/v1/messages");
        this.timeout = b.timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        String body = Json.write(toApi(request));
        HttpRequest httpRequest = HttpRequest.newBuilder(endpoint)
            .timeout(timeout)
            .header("x-api-key", apiKey)
            .header("anthropic-version", API_VERSION)
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        HttpResponse<String> response;
        try {
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new AiException("Cannot reach the Anthropic API: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiException("Interrupted while calling the Anthropic API", e);
        }
        if (response.statusCode() != 200) {
            throw new AiException("Anthropic API returned " + response.statusCode() + ": " + response.body());
        }
        return fromApi(response.body());
    }

    private Map<String, Object> toApi(ChatRequest request) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", model);
        out.put("max_tokens", request.maxTokens());
        if (request.system() != null && !request.system().isBlank()) {
            out.put("system", request.system());
        }
        List<Object> messages = new ArrayList<>();
        for (Message message : request.messages()) {
            List<Object> content = new ArrayList<>();
            for (Part part : message.parts()) {
                content.add(switch (part) {
                    case Part.Text t -> Map.of("type", "text", "text", t.text());
                    case Part.ToolCall c -> Map.of("type", "tool_use", "id", c.id(), "name", c.name(), "input", c.arguments());
                    case Part.ToolResult r -> Map.of("type", "tool_result", "tool_use_id", r.callId(),
                        "content", r.content(), "is_error", r.isError());
                });
            }
            messages.add(Map.of("role", message.role() == Role.USER ? "user" : "assistant", "content", content));
        }
        out.put("messages", messages);
        if (!request.tools().isEmpty()) {
            List<Object> tools = new ArrayList<>();
            for (ToolSpec spec : request.tools()) {
                tools.add(Map.of("name", spec.name(), "description", spec.description(), "input_schema", spec.inputSchema()));
            }
            out.put("tools", tools);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static ChatResponse fromApi(String json) {
        Map<String, Object> response = (Map<String, Object>) Json.parse(json);
        List<Part> parts = new ArrayList<>();
        for (Object block : (List<Object>) response.getOrDefault("content", List.of())) {
            Map<String, Object> b = (Map<String, Object>) block;
            switch (String.valueOf(b.get("type"))) {
                case "text" -> parts.add(new Part.Text((String) b.get("text")));
                case "tool_use" -> parts.add(new Part.ToolCall((String) b.get("id"), (String) b.get("name"),
                    (Map<String, Object>) b.get("input")));
                default -> {
                    // Other block types (for example thinking) aren't surfaced in v1.
                }
            }
        }
        StopReason stop = switch (String.valueOf(response.get("stop_reason"))) {
            case "end_turn", "stop_sequence" -> StopReason.END_TURN;
            case "tool_use" -> StopReason.TOOL_USE;
            case "max_tokens" -> StopReason.MAX_TOKENS;
            default -> StopReason.OTHER;
        };
        Map<String, Object> usage = (Map<String, Object>) response.getOrDefault("usage", Map.of());
        long in = usage.get("input_tokens") instanceof Number n ? n.longValue() : 0;
        long out = usage.get("output_tokens") instanceof Number n ? n.longValue() : 0;
        return new ChatResponse(new Message(Role.ASSISTANT, parts), stop, new Usage(in, out));
    }

    /** Fluent builder. {@link #build()} checks the settings. */
    public static final class Builder {
        private String apiKey;
        private String model;
        private String baseUrl = "https://api.anthropic.com";
        private Duration timeout = Duration.ofSeconds(120);

        public Builder apiKey(String key) {
            this.apiKey = key;
            return this;
        }

        /** Reads ANTHROPIC_API_KEY from the environment. */
        public Builder apiKeyFromEnv() {
            this.apiKey = System.getenv("ANTHROPIC_API_KEY");
            return this;
        }

        public Builder model(String modelName) {
            this.model = modelName;
            return this;
        }

        public Builder baseUrl(String url) {
            this.baseUrl = url;
            return this;
        }

        public Builder timeout(Duration value) {
            this.timeout = value;
            return this;
        }

        public AnthropicChatModel build() {
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalStateException("AnthropicChatModel needs an API key: set ANTHROPIC_API_KEY in .env"
                    + " and reference it from config, or call apiKey(...).");
            }
            if (model == null || model.isBlank()) {
                throw new IllegalStateException("AnthropicChatModel needs a model name, for example from"
                    + " ai.anthropic.model in application.yml.");
            }
            return new AnthropicChatModel(this);
        }
    }
}
