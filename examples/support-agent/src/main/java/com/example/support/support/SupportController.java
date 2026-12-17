package com.example.support.support;

import dev.blackmarlin.ai.Agent;
import dev.blackmarlin.ai.Part;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.http.HttpStatusException;

/**
 * Public so the demo runs without sign-in. Each question costs model tokens, so a real app puts
 * this behind @Authenticated and a rate limit.
 */
@Controller("/support")
@Public
public class SupportController {

    private final Agent agent;

    public SupportController(Agent agent) {
        this.agent = agent;
    }

    @Post("/ask")
    public AskResponse ask(@Body AskRequest request) {
        if (request.question() == null || request.question().isBlank()) {
            throw HttpStatusException.badRequest("question is required");
        }
        var result = agent.run(request.conversationId(), request.question());
        return new AskResponse(result.text(), result.steps(),
            result.toolCalls().stream().map(Part.ToolCall::name).distinct().toList());
    }
}
