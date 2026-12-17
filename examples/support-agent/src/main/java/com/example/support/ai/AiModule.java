package com.example.support.ai;

import dev.blackmarlin.ai.ChatModel;
import dev.blackmarlin.ai.anthropic.AnthropicChatModel;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;

/**
 * Provides the chat model. With {@code ai.anthropic.api-key} set (ANTHROPIC_API_KEY in .env) it
 * uses Anthropic; otherwise it falls back to a scripted demo model that needs no network.
 */
@Module(exports = ChatModel.class)
public final class AiModule {

    private static final System.Logger LOG = System.getLogger(AiModule.class.getName());

    @Provides
    static ChatModel chatModel(Config config) {
        var apiKey = config.get("ai.anthropic.api-key");
        if (apiKey.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "ANTHROPIC_API_KEY isn't set: using the offline demo model.");
            return DemoModel.create();
        }
        return AnthropicChatModel.builder()
            .apiKey(apiKey.get())
            .model(config.require("ai.anthropic.model"))
            .build();
    }
}
