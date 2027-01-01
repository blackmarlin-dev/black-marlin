package dev.blackmarlin.chat.app;

import dev.blackmarlin.chat.ChatPush;
import dev.blackmarlin.chat.ChatPushMessage;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps what chat asked to push, for the push test. */
public final class RecordingPush implements ChatPush {

    /** A member read everything in a conversation. */
    public record Read(String member, UUID conversationId) {
    }

    private final List<ChatPushMessage> messages = new CopyOnWriteArrayList<>();
    private final List<Read> reads = new CopyOnWriteArrayList<>();

    @Override
    public void message(ChatPushMessage message) {
        messages.add(message);
    }

    @Override
    public void read(String member, UUID conversationId) {
        reads.add(new Read(member, conversationId));
    }

    /** The messages pushed to one member, oldest first. */
    public List<ChatPushMessage> messagesFor(String member) {
        return messages.stream().filter(m -> m.member().equals(member)).toList();
    }

    /** The conversations one member read to the end. */
    public List<UUID> readsBy(String member) {
        return reads.stream().filter(r -> r.member().equals(member)).map(Read::conversationId).toList();
    }
}
