package dev.blackmarlin.ai;

/**
 * A chat model. Provider modules implement it: {@code AnthropicChatModel} first, OpenAI-compatible
 * APIs next. Calls block, which is fine on virtual threads.
 */
@FunctionalInterface
public interface ChatModel {
    ChatResponse chat(ChatRequest request);
}
