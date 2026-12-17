package dev.blackmarlin.ai;

import java.util.List;

/** One call to a chat model. */
public record ChatRequest(String system, List<Message> messages, List<ToolSpec> tools, int maxTokens) {

    public ChatRequest {
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
    }

    /** The last message, usually the newest user input or tool results. */
    public Message lastMessage() {
        return messages.getLast();
    }
}
