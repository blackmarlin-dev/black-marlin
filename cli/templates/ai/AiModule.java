package {{basePkg}}.ai;

import dev.blackmarlin.ai.ChatModel;
import dev.blackmarlin.ai.anthropic.AnthropicChatModel;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;

/**
 * The app's chat model: Anthropic's, with the key and model name from ANTHROPIC_API_KEY and
 * ANTHROPIC_MODEL in .env. Import this module to inject ChatModel into an Agent. Tests replace it
 * with FakeChatModel, so they never call the API. Added by `marlin add ai`.
 */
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
