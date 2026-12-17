package dev.blackmarlin.ai;

import java.util.Map;

/** One piece of a message: text, a tool call from the model, or a tool result sent back. */
public sealed interface Part permits Part.Text, Part.ToolCall, Part.ToolResult {

    record Text(String text) implements Part {
    }

    /** The model asks to call a tool with arguments. */
    record ToolCall(String id, String name, Map<String, Object> arguments) implements Part {
        public ToolCall {
            arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
        }
    }

    /** The result of a tool call, sent back to the model. */
    record ToolResult(String callId, String content, boolean isError) implements Part {
    }
}
