package dev.blackmarlin.ai;

import java.util.List;

/** What an agent run produced. */
public record AgentResult(String text, int steps, List<Part.ToolCall> toolCalls, Usage usage, List<Message> transcript) {
}
