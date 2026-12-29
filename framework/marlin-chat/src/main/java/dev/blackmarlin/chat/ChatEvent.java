package dev.blackmarlin.chat;

import java.util.List;
import java.util.UUID;

/**
 * What happens in the chat, as app events (ADR 0089) when {@link Chat.Builder#events} is set.
 * Listen with {@code @OnEvent}, such as for a bot that answers messages:
 *
 * <pre>{@code
 * @OnEvent(when = OnEvent.When.AFTER_COMMIT, async = true)
 * void answer(ChatEvent.MessageSent sent) { ... }
 * }</pre>
 *
 * Events are emitted inside the change's transaction, so {@code AFTER_COMMIT} listeners only see
 * what was stored.
 */
public sealed interface ChatEvent {

    /** The conversation the event is about. */
    UUID conversationId();

    /** A direct conversation or a group was created, with its first members. */
    record ConversationCreated(UUID conversationId, Conversation.Kind kind, String by, List<String> members)
        implements ChatEvent {
    }

    /** {@code by} added {@code account} to a group. */
    record MemberJoined(UUID conversationId, String account, String by) implements ChatEvent {
    }

    /** {@code account} left a group, or {@code by} removed them. */
    record MemberLeft(UUID conversationId, String account, String by) implements ChatEvent {
    }

    /** A member sent a message. */
    record MessageSent(UUID conversationId, ChatMessage message) implements ChatEvent {
    }

    /** A message's text changed. */
    record MessageEdited(UUID conversationId, dev.blackmarlin.chat.MessageEdited edited) implements ChatEvent {
    }

    /** A message was deleted for everyone. */
    record MessageDeleted(UUID conversationId, dev.blackmarlin.chat.MessageDeleted deleted) implements ChatEvent {
    }

    /** A member's devices received the conversation up to {@code upTo}. */
    record MessageDelivered(UUID conversationId, String account, long upTo) implements ChatEvent {
    }

    /** A member read the conversation, or with {@code thread} a thread, up to {@code upTo}. */
    record MessageRead(UUID conversationId, String account, long upTo, UUID thread) implements ChatEvent {
    }

    /** A member reacted or took a reaction back. */
    record Reacted(UUID conversationId, ReactionChanged reaction) implements ChatEvent {
    }

    /** A message was pinned or unpinned. */
    record Pinned(UUID conversationId, PinChanged pin) implements ChatEvent {
    }

    /** A member reported a message to moderators. */
    record Reported(UUID conversationId, Report report) implements ChatEvent {
    }
}
