package {{pkg}};

import dev.blackmarlin.chat.ChatMessage;
import dev.blackmarlin.chat.ChatPush;
import dev.blackmarlin.chat.ChatPushMessage;
import dev.blackmarlin.chat.Conversation;
import dev.blackmarlin.notifications.Delivery;
import dev.blackmarlin.notifications.Notifications;
import java.util.UUID;

/**
 * Tells members who aren't connected about new messages through Notifications (ADR 0099):
 * ChatMessageNotice for a message and ChatMention when a group message names them. A
 * conversation's unread messages share one key, so they collapse into one notification ("Ada:
 * 3 new messages"), and an account mutes a conversation with PUT /notifications/mutes and
 * {"key": "chat:<conversation id>"}. Mentions have a key of their own, so they still arrive.
 * Reading a conversation to the end withdraws both. Added by `marlin add notifications`.
 */
public final class ChatNotices implements ChatPush {

    private final Notifications notifications;

    public ChatNotices(Notifications notifications) {
        this.notifications = notifications;
    }

    /** The key a conversation's messages are sent with, and muted by. */
    public static String key(UUID conversationId) {
        return "chat:" + conversationId;
    }

    /** The key a conversation's mentions are sent with. */
    public static String mentionsKey(UUID conversationId) {
        return key(conversationId) + ":mentions";
    }

    @Override
    public void message(ChatPushMessage push) {
        ChatMessage message = push.message();
        UUID id = push.conversationId();
        String sender = name(message.sender());
        if (push.mention() && push.kind() == Conversation.Kind.GROUP) {
            notifications.notify(push.member(),
                new ChatMention(id, message.seq(), sender, push.title(), text(message)),
                Delivery.key(mentionsKey(id)).withDelay(push.delay()));
        } else {
            notifications.notify(push.member(),
                new ChatMessageNotice(id, message.seq(), sender, push.title(), text(message)),
                Delivery.key(key(id)).withDelay(push.delay()));
        }
    }

    @Override
    public void read(String member, UUID conversationId) {
        notifications.withdraw(member, key(conversationId));
        notifications.withdraw(member, mentionsKey(conversationId));
    }

    /** The name a notification shows for an account. Return the app's display name, such as from a profile. */
    private String name(String account) {
        return account;
    }

    private static String text(ChatMessage message) {
        if (message.text() != null && !message.text().isBlank()) {
            return message.text();
        }
        int files = message.attachments().size();
        return files == 1 ? "Sent a file" : "Sent " + files + " files";
    }
}
