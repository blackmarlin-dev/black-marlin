package dev.blackmarlin.chat;

import java.time.Duration;
import java.util.UUID;

/**
 * A message for one member who isn't connected, for {@link ChatPush}.
 *
 * @param member         who it's for
 * @param conversationId the conversation
 * @param kind           direct or group
 * @param title          the group's title, or null for a direct conversation
 * @param message        the message, with its sender, text, files and seq
 * @param mention        whether the message names the member
 * @param delay          how long to wait before sending: {@code marlin.chat.push-delay}, 3s by default
 */
public record ChatPushMessage(String member, UUID conversationId, Conversation.Kind kind, String title, ChatMessage message,
                              boolean mention, Duration delay) {
}
