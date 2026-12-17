package dev.blackmarlin.ai;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * A model for tests and offline demos: replies come from a script or a function, never a
 * network call. It records every request so tests can check what the agent sent.
 *
 * <pre>{@code
 * var model = FakeChatModel.scripted(
 *     FakeChatModel.callTool("order_status", Map.of("orderId", id)),
 *     FakeChatModel.reply("Your order has shipped."));
 * }</pre>
 */
public final class FakeChatModel implements ChatModel {

    private final Function<ChatRequest, ChatResponse> responder;
    private final List<ChatRequest> requests = Collections.synchronizedList(new ArrayList<>());

    private FakeChatModel(Function<ChatRequest, ChatResponse> responder) {
        this.responder = responder;
    }

    /** Replies with the given responses in order. */
    public static FakeChatModel scripted(ChatResponse... responses) {
        Deque<ChatResponse> queue = new ArrayDeque<>(List.of(responses));
        return new FakeChatModel(request -> {
            ChatResponse next = queue.poll();
            if (next == null) {
                throw new AiException("FakeChatModel ran out of scripted responses");
            }
            return next;
        });
    }

    /** Replies by calling a function, for demos that react to the input. */
    public static FakeChatModel of(Function<ChatRequest, ChatResponse> responder) {
        return new FakeChatModel(responder);
    }

    public static ChatResponse reply(String text) {
        return new ChatResponse(Message.assistant(text), StopReason.END_TURN, new Usage(10, 10));
    }

    public static ChatResponse callTool(String name, Map<String, Object> arguments) {
        Part call = new Part.ToolCall("call_" + UUID.randomUUID().toString().substring(0, 8), name, arguments);
        return new ChatResponse(new Message(Role.ASSISTANT, List.of(call)), StopReason.TOOL_USE, new Usage(10, 5));
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        requests.add(request);
        return responder.apply(request);
    }

    public List<ChatRequest> requests() {
        return List.copyOf(requests);
    }
}
