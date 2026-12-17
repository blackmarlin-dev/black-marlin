package dev.blackmarlin.ai;

import java.util.Map;

/** What a model sees of a tool: its name, description and JSON Schema for its input. */
public record ToolSpec(String name, String description, Map<String, Object> inputSchema) {
}
