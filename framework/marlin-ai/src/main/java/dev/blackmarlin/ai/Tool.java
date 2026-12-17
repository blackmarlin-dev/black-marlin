package dev.blackmarlin.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A tool an agent can call, built fluently:
 *
 * <pre>{@code
 * Tool.builder("order_status")
 *     .description("Look up an order's status by its ID")
 *     .param("orderId", "string", "The order's UUID", true)
 *     .handler(args -> orders.status(UUID.fromString((String) args.get("orderId"))))
 *     .build();
 * }</pre>
 */
public record Tool(ToolSpec spec, ToolHandler handler) {

    public String name() {
        return spec.name();
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    public static final class Builder {
        private final String name;
        private String description = "";
        private final Map<String, Object> properties = new LinkedHashMap<>();
        private final List<String> required = new ArrayList<>();
        private ToolHandler handler;

        private Builder(String name) {
            if (!name.matches("[a-zA-Z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Tool name '" + name + "' must be 1-64 letters, digits, '_' or '-'.");
            }
            this.name = name;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /** Adds an input parameter. {@code type} is a JSON Schema type: string, integer, number, boolean, object, array. */
        public Builder param(String paramName, String type, String paramDescription, boolean isRequired) {
            properties.put(paramName, Map.of("type", type, "description", paramDescription));
            if (isRequired) {
                required.add(paramName);
            }
            return this;
        }

        public Builder handler(ToolHandler toolHandler) {
            this.handler = toolHandler;
            return this;
        }

        public Tool build() {
            if (handler == null) {
                throw new IllegalStateException("Tool " + name + " needs a handler(...)");
            }
            if (description.isBlank()) {
                throw new IllegalStateException("Tool " + name + " needs a description(...): the model reads it to decide when to call the tool.");
            }
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", Map.copyOf(properties));
            schema.put("required", List.copyOf(required));
            return new Tool(new ToolSpec(name, description, schema), handler);
        }
    }
}
