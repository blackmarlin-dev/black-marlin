package dev.blackmarlin.chat;

import java.util.UUID;

/**
 * Tells members who aren't connected about new messages (ADR 0099, CH5), such as with a push
 * notification through marlin-notifications. In an app with chat, `marlin add notifications`
 * writes one, {@code chat/ChatNotices}, with the app's own {@code chat.message} and
 * {@code chat.mention} notification types, and passes it to {@code Chat.builder(...).push(...)}.
 */
public interface ChatPush {

    /**
     * A message for a member with no open connection to the app, after the message is stored.
     * {@link ChatPushMessage#delay()} says how long to wait before it buzzes a phone, so reading it
     * on another device in the meantime can withdraw it.
     */
    void message(ChatPushMessage message);

    /** The member has read everything in the conversation, on one of its devices. */
    void read(String member, UUID conversationId);
}
