package dev.blackmarlin.ai;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps conversations in memory, trimmed to the last {@code maxMessages}. Lost on restart. */
public final class InMemoryMemory implements Memory {

    private final Map<String, List<Message>> conversations = new ConcurrentHashMap<>();
    private final int maxMessages;

    public InMemoryMemory() {
        this(50);
    }

    public InMemoryMemory(int maxMessages) {
        this.maxMessages = maxMessages;
    }

    @Override
    public List<Message> load(String conversationId) {
        return conversations.getOrDefault(conversationId, List.of());
    }

    @Override
    public void save(String conversationId, List<Message> messages) {
        int from = Math.max(0, messages.size() - maxMessages);
        // Never start a stored conversation with a tool result the model can't match to a call.
        while (from < messages.size() && messages.get(from).parts().stream().anyMatch(Part.ToolResult.class::isInstance)) {
            from++;
        }
        conversations.put(conversationId, List.copyOf(messages.subList(from, messages.size())));
    }
}
