package {{pkg}};

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.chat.Chat;
import dev.blackmarlin.chat.ChatMessage;
import dev.blackmarlin.chat.Conversation;
import dev.blackmarlin.chat.ConversationLeft;
import dev.blackmarlin.chat.ConversationRead;
import dev.blackmarlin.chat.InConversation;
import dev.blackmarlin.chat.MessageDeleted;
import dev.blackmarlin.chat.MessageEdited;
import dev.blackmarlin.chat.MessageHidden;
import dev.blackmarlin.chat.MessageSent;
import dev.blackmarlin.chat.PinChanged;
import dev.blackmarlin.chat.ReactionChanged;
import dev.blackmarlin.chat.ReceiptMoved;
import dev.blackmarlin.chat.SendMessage;
import dev.blackmarlin.chat.ThreadRead;
import dev.blackmarlin.chat.TypingNotice;
import dev.blackmarlin.chat.UpTo;
import dev.blackmarlin.sockets.OnClose;
import dev.blackmarlin.sockets.OnMessage;
import dev.blackmarlin.sockets.OnOpen;
import dev.blackmarlin.sockets.Presence;
import dev.blackmarlin.sockets.Sends;
import dev.blackmarlin.sockets.Socket;
import dev.blackmarlin.sockets.SocketSession;

/**
 * The chat's live side. Clients send messages, say how far they've received and read, and type;
 * they get new messages, ticks and who's typing. Each connection joins the presence rooms of its
 * conversations (chat:<id>), so members see who's online, away or busy. Added by `marlin add chat`.
 */
@Authenticated
@Presence(statuses = {"online", "away", "busy"})
@Sends(type = "message.sent", data = MessageSent.class)
@Sends(type = "message.new", data = ChatMessage.class)
@Sends(type = "message.delivered", data = ReceiptMoved.class)
@Sends(type = "message.read", data = ReceiptMoved.class)
@Sends(type = "conversation.new", data = Conversation.class)
@Sends(type = "conversation.read", data = ConversationRead.class)
@Sends(type = "conversation.left", data = ConversationLeft.class)
@Sends(type = "message.edited", data = MessageEdited.class)
@Sends(type = "message.deleted", data = MessageDeleted.class)
@Sends(type = "message.hidden", data = MessageHidden.class)
@Sends(type = "message.reaction", data = ReactionChanged.class)
@Sends(type = "message.pinned", data = PinChanged.class)
@Sends(type = "thread.read", data = ThreadRead.class)
@Sends(type = "chat.typing", data = TypingNotice.class)
@Socket("/chat")
public class ChatSocket {

    private final Chat chat;

    public ChatSocket(Chat chat) {
        this.chat = chat;
    }

    @OnOpen
    public void opened(SocketSession session) {
        chat.opened(session);
    }

    /** Stores the message; this connection gets message.sent, every member's others message.new. */
    @OnMessage("send")
    public void send(SocketSession session, SendMessage message) {
        chat.send(session, message);
    }

    /** This device has the conversation up to seq: send it on receipt, and after a sync. */
    @OnMessage("delivered")
    public void delivered(SocketSession session, UpTo upTo) {
        chat.delivered(session, upTo);
    }

    /** The conversation, or with thread a thread, is on screen up to seq. */
    @OnMessage("read")
    public void read(SocketSession session, UpTo upTo) {
        chat.read(session, upTo);
    }

    /** Send while the user types; the others hear it at most every 3 seconds. */
    @OnMessage("typing")
    public void typing(SocketSession session, InConversation conversation) {
        chat.typing(session, conversation);
    }

    /** Joins a conversation's presence room, such as after conversation.new. */
    @OnMessage("join")
    public void join(SocketSession session, InConversation conversation) {
        chat.join(session, conversation);
    }

    @OnClose
    public void closed(SocketSession session) {
        chat.closed(session);
    }
}
