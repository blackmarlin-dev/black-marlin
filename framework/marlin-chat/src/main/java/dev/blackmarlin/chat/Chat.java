package dev.blackmarlin.chat;

import dev.blackmarlin.chat.ChatMessage.Type;
import dev.blackmarlin.chat.ChatStore.MemberRow;
import dev.blackmarlin.chat.ChatStore.MemberView;
import dev.blackmarlin.chat.Conversation.Kind;
import dev.blackmarlin.chat.Conversation.Role;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Ids;
import dev.blackmarlin.sockets.SocketSession;
import dev.blackmarlin.sockets.Sockets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Conversations and their messages (ADR 0099). Messages are ordered by a sequence number per
 * conversation and sent once, however often a client retries; each member's delivered and read
 * numbers give the ticks and the unread counts; {@link #sync} catches a client up after it was
 * offline. Every read and write checks that the caller is a member: an id alone gives nothing.
 *
 * <p>The chat socket and controller {@code marlin add chat} writes call it. What changes reaches
 * the members' connections on the chat socket once the transaction commits:
 * {@code message.sent} to the connection that sent a message, {@code message.new} to every
 * member's other connections, {@code message.delivered} and {@code message.read} to senders,
 * {@code conversation.new}, {@code conversation.read}, {@code conversation.left} and
 * {@code chat.typing}.
 */
public final class Chat {

    /** The presence room of a conversation: {@code chat:<id>}. */
    public static final String ROOM = "chat:";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.chat");
    private static final int HISTORY_PAGE = 50;
    private static final int HISTORY_MAX = 100;
    private static final int ROOMS_ON_OPEN = 500;
    private static final long TYPING_EVERY_MS = 3_000;

    private final ChatStore store;
    private final Db db;
    private final Sockets sockets;
    private final Clock clock;
    private final int maxLength;
    private final int maxMembers;
    private final int syncPage;
    private final Map<String, Long> typedAt = new ConcurrentHashMap<>();

    private Chat(Builder builder) {
        this.db = builder.db;
        this.store = new ChatStore(builder.db);
        this.sockets = builder.sockets;
        this.clock = builder.clock;
        this.maxLength = builder.maxLength;
        this.maxMembers = builder.maxMembers;
        this.syncPage = builder.syncPage;
        sockets.onOffline(account -> {
            try {
                store.lastSeen(account, clock.instant());
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't save when " + account + " was last seen: " + e.getMessage());
            }
        });
    }

    /** A chat on {@code db}'s tables, sending to connections through {@code sockets}. */
    public static Builder builder(Db db, Sockets sockets) {
        return new Builder(db, sockets);
    }

    // Conversations

    /** The direct conversation of two accounts, created the first time either asks. */
    public Conversation direct(String me, String them) {
        String other = required(them, "with", "the account to talk to");
        if (other.equals(me)) {
            throw HttpStatusException.badRequest("A direct conversation needs another account: with is your own.");
        }
        String key = me.compareTo(other) < 0 ? me + "\n" + other : other + "\n" + me;
        UUID id = db.inTransaction(tx -> {
            Optional<UUID> existing = store.direct(key);
            if (existing.isPresent()) {
                return existing.get();
            }
            UUID created = Ids.uuidV7();
            Instant now = clock.instant();
            if (!store.insertDirect(created, key, me, now)) {
                return store.direct(key).orElseThrow();
            }
            store.join(created, me, Role.MEMBER, 1, now);
            store.join(created, other, Role.MEMBER, 1, now);
            db.afterCommit(() -> conversationNew(created, List.of(me, other)));
            return created;
        });
        return store.summary(me, id).orElseThrow();
    }

    /** A group with the caller as its owner and {@code group.members()} as members. */
    public Conversation group(String owner, NewGroup group) {
        String title = title(group.title());
        Set<String> members = new LinkedHashSet<>();
        members.add(owner);
        for (String member : group.members() == null ? List.<String>of() : group.members()) {
            members.add(required(member, "members", "each member's account"));
        }
        if (members.size() > maxMembers) {
            throw HttpStatusException.badRequest("A group has at most " + maxMembers + " members, and this one has "
                + members.size() + ". Raise marlin.chat.max-members if the app needs bigger groups.");
        }
        UUID id = Ids.uuidV7();
        db.inTransaction(tx -> {
            Instant now = clock.instant();
            store.insertConversation(id, Kind.GROUP, title, null, owner, now);
            long seq = store.nextSeq(id, now);
            store.insert(new ChatMessage(Ids.uuidV7(), id, seq, owner, null, Type.CREATED, title, null, now));
            for (String member : members) {
                store.join(id, member, member.equals(owner) ? Role.OWNER : Role.MEMBER, seq, now);
            }
            store.moveTo(id, owner, seq, seq);
            db.afterCommit(() -> conversationNew(id, List.copyOf(members)));
            return null;
        });
        return store.summary(owner, id).orElseThrow();
    }

    /** The conversations the account is in, latest activity first. */
    public List<Conversation> conversations(String account) {
        return store.summaries(account);
    }

    /** One conversation the account is in. */
    public Conversation conversation(String account, UUID id) {
        member(id, account);
        return store.summary(account, id).orElseThrow();
    }

    /** Renames a group; its owner and admins can. */
    public Conversation rename(String account, UUID id, RenameConversation rename) {
        String title = title(rename.title());
        db.inTransaction(tx -> {
            locked(id);
            MemberRow me = manager(id, account, "rename it");
            Instant now = clock.instant();
            store.rename(id, title);
            note(me.conversationId(), account, Type.RENAMED, title, null, now);
            return null;
        });
        return store.summary(account, id).orElseThrow();
    }

    /** The conversation's members, in the order they joined, with who's online. */
    public List<ChatMember> members(String account, UUID id) {
        member(id, account);
        boolean iShowReads = store.showsReads(account);
        return store.members(id).stream().map(view -> view(view, iShowReads)).toList();
    }

    /** Adds an account to a group; its owner and admins can, and only the owner adds an admin. */
    public ChatMember addMember(String account, UUID id, AddMember add) {
        String newcomer = required(add.account(), "account", "the account to add");
        Role role = add.role() == null ? Role.MEMBER : add.role();
        if (role == Role.OWNER) {
            throw HttpStatusException.badRequest("A group has one owner. Add " + newcomer + " as a member or admin, then"
                + " the owner can hand the group over by changing their role to OWNER.");
        }
        db.inTransaction(tx -> {
            locked(id);
            MemberRow me = manager(id, account, "add members");
            if (role == Role.ADMIN && me.role() != Role.OWNER) {
                throw new HttpStatusException(403, "Only the group's owner adds an admin. Add " + newcomer
                    + " as a member.");
            }
            if (store.member(id, newcomer).filter(MemberRow::active).isPresent()) {
                throw HttpStatusException.conflict(newcomer + " is already a member of this group.");
            }
            int count = store.accounts(id).size();
            if (count >= maxMembers) {
                throw HttpStatusException.conflict("The group has " + count + " members, the most it can have. Raise"
                    + " marlin.chat.max-members if the app needs bigger groups.");
            }
            Instant now = clock.instant();
            long seq = note(id, account, Type.ADDED, null, newcomer, now);
            store.join(id, newcomer, role, seq, now);
            db.afterCommit(() -> conversationNew(id, List.of(newcomer)));
            return null;
        });
        return memberView(account, id, newcomer);
    }

    /**
     * Takes a member out of a group, or the caller out when it's their own account. The owner and
     * admins remove members, and only the owner removes an admin. An owner who leaves hands the
     * group to the earliest admin, or else the earliest member.
     */
    public void removeMember(String account, UUID id, String member) {
        String target = required(member, "account", "the member to remove");
        db.inTransaction(tx -> {
            locked(id);
            if (target.equals(account)) {
                leave(id, account);
                return null;
            }
            MemberRow me = manager(id, account, "remove members");
            MemberRow them = store.member(id, target).filter(MemberRow::active)
                .orElseThrow(() -> HttpStatusException.notFound(target + " isn't a member of this group."));
            if (them.role() == Role.OWNER) {
                throw new HttpStatusException(403, "The owner can't be removed. They can leave, or hand the group to"
                    + " someone else first.");
            }
            if (them.role() == Role.ADMIN && me.role() != Role.OWNER) {
                throw new HttpStatusException(403, "Only the group's owner removes an admin.");
            }
            Instant now = clock.instant();
            note(id, account, Type.REMOVED, null, target, now);
            store.leave(id, target, now);
            db.afterCommit(() -> sockets.user(target).send("conversation.left", new ConversationLeft(id)));
            return null;
        });
    }

    /**
     * Gives a member of a group a new role; only the owner can. {@code OWNER} hands the group over,
     * and the old owner becomes an admin, so there's always one owner.
     */
    public ChatMember changeRole(String account, UUID id, String member, ChangeRole change) {
        String target = required(member, "account", "the member");
        if (change.role() == null) {
            throw HttpStatusException.badRequest("role is missing: send OWNER, ADMIN or MEMBER.");
        }
        db.inTransaction(tx -> {
            locked(id);
            MemberRow me = group(id, account);
            if (me.role() != Role.OWNER) {
                throw new HttpStatusException(403, "Only the group's owner changes roles.");
            }
            if (target.equals(account)) {
                throw HttpStatusException.badRequest("You're the owner. To step down, make another member the owner:"
                    + " you then become an admin.");
            }
            MemberRow them = store.member(id, target).filter(MemberRow::active)
                .orElseThrow(() -> HttpStatusException.notFound(target + " isn't a member of this group."));
            if (them.role() == change.role()) {
                return null;
            }
            Instant now = clock.instant();
            if (change.role() == Role.OWNER) {
                store.role(id, account, Role.ADMIN);
            }
            store.role(id, target, change.role());
            note(id, account, Type.ROLE, change.role().name(), target, now);
            return null;
        });
        return memberView(account, id, target);
    }

    // Messages

    /** Sends text over HTTP. A retry with the same {@code clientId} returns the stored message. */
    public ChatMessage send(String account, UUID conversationId, NewMessage message) {
        return send(account, conversationId, message.clientId(), message.text(), null);
    }

    /**
     * Sends text from the chat socket. The connection gets {@code message.sent} once it's stored,
     * and every member's other connections {@code message.new}. A retry with the same {@code
     * clientId} gets {@code message.sent} again, and nobody gets the message twice.
     */
    public ChatMessage send(SocketSession session, SendMessage message) {
        return send(session.user().subject(), message.conversationId(), message.clientId(), message.text(), session);
    }

    private ChatMessage send(String account, UUID conversationId, String clientId, String text, SocketSession session) {
        UUID id = conversationId(conversationId);
        String client = required(clientId, "clientId", "your own id for the message, such as a UUID, so a retry isn't"
            + " sent twice");
        if (client.length() > 64) {
            throw HttpStatusException.badRequest("clientId is " + client.length() + " characters; the most is 64.");
        }
        if (text == null || text.isBlank()) {
            throw HttpStatusException.badRequest("text is missing: send the message's text.");
        }
        if (text.length() > maxLength) {
            throw HttpStatusException.badRequest("The text is " + text.length() + " characters; the most is " + maxLength
                + " (marlin.chat.max-length).");
        }
        return db.inTransaction(tx -> {
            locked(id);
            member(id, account);
            Optional<ChatMessage> earlier = store.byClientId(id, account, client);
            if (earlier.isPresent()) {
                if (session != null) {
                    db.afterCommit(() -> session.send("message.sent", new MessageSent(client, earlier.get())));
                }
                return earlier.get();
            }
            Instant now = clock.instant();
            long seq = store.nextSeq(id, now);
            ChatMessage stored = new ChatMessage(Ids.uuidV7(), id, seq, account, client, Type.TEXT, text, null, now);
            store.insert(stored);
            store.moveTo(id, account, seq, seq);
            db.afterCommit(() -> {
                Sockets.Room members = sockets.users(store.accounts(id));
                if (session != null) {
                    session.send("message.sent", new MessageSent(client, stored));
                    members = members.except(session);
                }
                members.send("message.new", stored);
            });
            return stored;
        });
    }

    /**
     * Up to {@code limit} messages (50 by default, at most 100) before seq {@code before} (the
     * latest when null), oldest first. A member sees messages from when they joined.
     */
    public List<ChatMessage> history(String account, UUID id, Long before, Integer limit) {
        MemberRow me = member(id, account);
        int size = limit == null ? HISTORY_PAGE : limit;
        if (size < 1 || size > HISTORY_MAX) {
            throw HttpStatusException.badRequest("limit is " + size + "; ask for 1 to " + HISTORY_MAX + " messages.");
        }
        return store.history(id, me.visibleFrom(), before == null ? me.lastSeq() + 1 : before, size);
    }

    /**
     * The account's devices have received the conversation up to {@code upTo.seq()}. Senders whose
     * messages every other member now has get {@code message.delivered}.
     */
    public void delivered(String account, UpTo upTo) {
        moved(account, upTo, false);
    }

    /**
     * The account has read the conversation up to {@code upTo.seq()}, which also delivers it. Its
     * other connections get {@code conversation.read}, and senders whose messages every other member
     * has now read get {@code message.read}, unless the account hides its reads.
     */
    public void read(String account, UpTo upTo) {
        moved(account, upTo, true);
    }

    private void moved(String account, UpTo upTo, boolean read) {
        UUID id = conversationId(upTo.conversationId());
        if (upTo.seq() < 0) {
            throw HttpStatusException.badRequest("seq is " + upTo.seq() + "; send the highest seq received or read.");
        }
        db.inTransaction(tx -> {
            store.lockMember(id, account);
            MemberRow me = member(id, account);
            long target = Math.min(upTo.seq(), me.lastSeq());
            long delivered = Math.max(me.deliveredUpTo(), target);
            long readTo = read ? Math.max(me.readUpTo(), target) : me.readUpTo();
            if (delivered == me.deliveredUpTo() && readTo == me.readUpTo()) {
                return null;
            }
            store.moveTo(id, account, delivered, readTo);
            List<Runnable> sends = new ArrayList<>();
            receipts(id, account, "delivered_up_to", me.deliveredUpTo(), delivered, false, "message.delivered", sends);
            if (readTo > me.readUpTo()) {
                if (store.showsReads(account)) {
                    receipts(id, account, "read_up_to", me.readUpTo(), readTo, true, "message.read", sends);
                }
                long unread = Math.max(0, me.lastSeq() - readTo);
                sends.add(() -> sockets.user(account).send("conversation.read", new ConversationRead(id, readTo, unread)));
            }
            db.afterCommit(() -> sends.forEach(Runnable::run));
            return null;
        });
    }

    /**
     * Who of the senders of messages in {@code (from, to]} sees a tick move: for each, how far every
     * other member has got before and after this member's move.
     */
    private void receipts(UUID id, String mover, String column, long from, long to, boolean reads, String type,
                          List<Runnable> sends) {
        if (to <= from) {
            return;
        }
        for (String sender : store.senders(id, from, to, mover)) {
            if (reads && !store.showsReads(sender)) {
                continue;
            }
            Long others = store.othersUpTo(id, column, sender, mover, reads).orElse(null);
            long before = others == null ? from : Math.min(others, from);
            long after = others == null ? to : Math.min(others, to);
            if (after > before) {
                sends.add(() -> sockets.user(sender).send(type, new ReceiptMoved(id, after)));
            }
        }
    }

    /** Who of the other members has the message, and who has read it. */
    public List<Receipt> receipts(String account, UUID id, UUID messageId) {
        MemberRow me = member(id, account);
        ChatMessage message = store.message(id, messageId).filter(m -> m.seq() >= me.visibleFrom())
            .orElseThrow(() -> HttpStatusException.notFound("There's no message " + messageId + " in this conversation."));
        boolean iShowReads = store.showsReads(account);
        List<Receipt> receipts = new ArrayList<>();
        for (MemberView view : store.members(id)) {
            if (view.account().equals(message.sender()) || view.visibleFrom() > message.seq()) {
                continue;
            }
            Boolean read = iShowReads && view.showsReads() ? view.readUpTo() >= message.seq() : null;
            receipts.add(new Receipt(view.account(), view.deliveredUpTo() >= message.seq(), read));
        }
        return receipts;
    }

    /**
     * What changed for the account since {@code cursor}, across all its conversations. Without a
     * cursor: every conversation it's in, and a cursor to sync from. Sync again with the cursor the
     * answer gives straight away while {@code more} is true.
     */
    public ChatSync sync(String account, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            String horizon = store.horizon();
            return new ChatSync(store.summaries(account), List.of(), new Cursor(horizon, null, null).encode(), false);
        }
        Cursor from = Cursor.decode(cursor);
        String horizon;
        List<Conversation> conversations;
        if (from.after() == null) {
            // Taken before reading, so the next sync starts where this one can't have missed anything.
            horizon = store.horizon();
            conversations = store.changedSummaries(account, from.since());
        } else {
            horizon = from.horizon();
            conversations = List.of();
        }
        List<ChatStore.Changed> rows = store.changedMessages(account, from.since(), from.after(), syncPage + 1);
        boolean more = rows.size() > syncPage;
        List<ChatStore.Changed> page = more ? rows.subList(0, syncPage) : rows;
        Cursor next;
        if (more) {
            ChatStore.Changed last = page.getLast();
            next = new Cursor(from.since(), horizon, new Cursor.Position(last.transaction(),
                last.message().conversationId(), last.message().seq()));
        } else {
            next = new Cursor(horizon, null, null);
        }
        return new ChatSync(conversations, page.stream().map(ChatStore.Changed::message).toList(), next.encode(), more);
    }

    // Settings

    public ChatSettings settings(String account) {
        return new ChatSettings(store.showsReads(account));
    }

    /** Saves the account's settings. */
    public ChatSettings settings(String account, ChatSettings settings) {
        db.inTransaction(tx -> {
            store.showReads(account, settings.showReadReceipts());
            return null;
        });
        return settings(account);
    }

    // The chat socket

    /**
     * Joins a new connection to the presence rooms of the account's latest 500 conversations, so it
     * gets who's online in each. Call it from the socket's {@code @OnOpen}.
     */
    public void opened(SocketSession session) {
        for (UUID id : store.ids(session.user().subject(), ROOMS_ON_OPEN)) {
            session.join(ROOM + id);
        }
    }

    /** Joins the connection to one conversation's presence room, such as after {@code conversation.new}. */
    public void join(SocketSession session, InConversation conversation) {
        UUID id = conversationId(conversation.conversationId());
        member(id, session.user().subject());
        session.join(ROOM + id);
    }

    /**
     * Tells the conversation's other members the account is typing, at most once every 3 seconds per
     * connection. Nothing is stored.
     */
    public void typing(SocketSession session, InConversation conversation) {
        UUID id = conversationId(conversation.conversationId());
        String account = session.user().subject();
        long now = clock.millis();
        String key = session.id() + ":" + id;
        Long last = typedAt.get(key);
        if (last != null && now - last < TYPING_EVERY_MS) {
            return;
        }
        member(id, account);
        typedAt.put(key, now);
        List<String> others = store.accounts(id).stream().filter(a -> !a.equals(account)).toList();
        if (!others.isEmpty()) {
            sockets.users(others).send("chat.typing", new TypingNotice(id, account));
        }
    }

    /** Forgets what the connection was doing. Call it from the socket's {@code @OnClose}. */
    public void closed(SocketSession session) {
        String prefix = session.id() + ":";
        typedAt.keySet().removeIf(key -> key.startsWith(prefix));
    }

    // Helpers

    private void leave(UUID id, String account) {
        MemberRow me = group(id, account);
        Instant now = clock.instant();
        note(id, account, Type.LEFT, null, account, now);
        store.leave(id, account, now);
        if (me.role() == Role.OWNER) {
            store.successor(id, account).ifPresent(next -> {
                store.role(id, next, Role.OWNER);
                note(id, account, Type.ROLE, Role.OWNER.name(), next, now);
            });
        }
        db.afterCommit(() -> sockets.user(account).send("conversation.left", new ConversationLeft(id)));
    }

    /** Writes a note of what happened, as the next message, and sends it to the members after the commit. */
    private long note(UUID id, String by, Type type, String text, String about, Instant now) {
        long seq = store.nextSeq(id, now);
        ChatMessage note = new ChatMessage(Ids.uuidV7(), id, seq, by, null, type, text, about, now);
        store.insert(note);
        db.afterCommit(() -> sockets.users(store.accounts(id)).send("message.new", note));
        return seq;
    }

    private void conversationNew(UUID id, List<String> accounts) {
        for (String account : accounts) {
            store.summary(account, id).ifPresent(summary -> sockets.user(account).send("conversation.new", summary));
        }
    }

    private void locked(UUID id) {
        if (store.lock(id) < 0) {
            throw notFound(id);
        }
    }

    /** The caller's membership, or the same 404 as for a conversation that doesn't exist. */
    private MemberRow member(UUID id, String account) {
        return store.member(conversationId(id), account).filter(MemberRow::active).orElseThrow(() -> notFound(id));
    }

    private MemberRow group(UUID id, String account) {
        MemberRow me = member(id, account);
        if (me.kind() != Kind.GROUP) {
            throw HttpStatusException.badRequest("This is a direct conversation: it has two members, no title and no"
                + " roles.");
        }
        return me;
    }

    private MemberRow manager(UUID id, String account, String what) {
        MemberRow me = group(id, account);
        if (me.role() == Role.MEMBER) {
            throw new HttpStatusException(403, "Only the group's owner and admins " + what + ".");
        }
        return me;
    }

    private ChatMember memberView(String account, UUID id, String member) {
        boolean iShowReads = store.showsReads(account);
        return store.members(id).stream().filter(v -> v.account().equals(member)).findFirst()
            .map(v -> view(v, iShowReads)).orElseThrow();
    }

    private ChatMember view(MemberView view, boolean iShowReads) {
        boolean online = sockets.online(view.account());
        return new ChatMember(view.account(), view.role(), view.joinedAt(), view.deliveredUpTo(),
            iShowReads && view.showsReads() ? view.readUpTo() : null, online,
            online ? sockets.status(view.account()).orElse(null) : null, online ? null : view.lastSeen());
    }

    private static HttpStatusException notFound(UUID id) {
        return HttpStatusException.notFound("There's no conversation " + id + ".");
    }

    private static UUID conversationId(UUID id) {
        if (id == null) {
            throw HttpStatusException.badRequest("conversationId is missing: send the conversation's id.");
        }
        return id;
    }

    private static String title(String title) {
        String text = required(title, "title", "the group's title");
        if (text.length() > 200) {
            throw HttpStatusException.badRequest("title is " + text.length() + " characters; the most is 200.");
        }
        return text;
    }

    private static String required(String value, String name, String what) {
        if (value == null || value.isBlank()) {
            throw HttpStatusException.badRequest(name + " is missing: send " + what + ".");
        }
        return value.strip();
    }

    /** Settings for a {@link Chat}. */
    public static final class Builder {

        private final Db db;
        private final Sockets sockets;
        private Clock clock = Clock.systemUTC();
        private int maxLength = 4_000;
        private int maxMembers = 1_000;
        private int syncPage = 500;

        private Builder(Db db, Sockets sockets) {
            this.db = Objects.requireNonNull(db);
            this.sockets = Objects.requireNonNull(sockets);
        }

        /** The most characters a message's text may have: 4,000 by default. */
        public Builder maxLength(int maxLength) {
            this.maxLength = positive(maxLength, "marlin.chat.max-length");
            return this;
        }

        /** The most members a group may have: 1,000 by default. */
        public Builder maxMembers(int maxMembers) {
            this.maxMembers = positive(maxMembers, "marlin.chat.max-members");
            return this;
        }

        /** The most messages one sync answer holds; the client syncs again for the rest. 500 by default. */
        public Builder syncPage(int syncPage) {
            this.syncPage = positive(syncPage, "marlin.chat.sync-page");
            return this;
        }

        /** The clock messages are stamped with; for tests. */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /** Reads {@code marlin.chat.max-length}, {@code max-members} and {@code sync-page}. */
        public Builder fromConfig(Config config) {
            maxLength(config.getInt("marlin.chat.max-length", maxLength));
            maxMembers(config.getInt("marlin.chat.max-members", maxMembers));
            syncPage(config.getInt("marlin.chat.sync-page", syncPage));
            return this;
        }

        public Chat build() {
            return new Chat(this);
        }

        private static int positive(int value, String key) {
            if (value < 1) {
                throw new IllegalArgumentException(key + " is " + value + ". Use a number above 0, such as "
                    + (key.endsWith("length") ? "4000" : key.endsWith("page") ? "500" : "1000") + ".");
            }
            return value;
        }
    }
}
