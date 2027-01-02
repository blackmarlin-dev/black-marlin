package dev.blackmarlin.chat;

import dev.blackmarlin.chat.ChatMessage.Type;
import dev.blackmarlin.chat.ChatStore.AttachmentRow;
import dev.blackmarlin.chat.ChatStore.MemberRow;
import dev.blackmarlin.chat.ChatStore.MemberView;
import dev.blackmarlin.chat.Conversation.Kind;
import dev.blackmarlin.chat.Conversation.Role;
import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.RequestScope;
import dev.blackmarlin.core.http.Upload;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Ids;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.sockets.SocketSession;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.storage.PresignedUpload;
import dev.blackmarlin.storage.Storage;
import dev.blackmarlin.storage.StorageException;
import dev.blackmarlin.storage.StoredObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
 * {@code message.edited}, {@code message.deleted} and {@code message.reaction} to members,
 * {@code message.hidden} to an account's own connections, {@code conversation.new},
 * {@code conversation.read}, {@code conversation.left}, {@code message.pinned}, {@code thread.read}
 * and {@code chat.typing}.
 *
 * <p>Each step is also a {@link ChatEvent} on the app's events, when the builder has them, so the
 * app can count, notify or moderate. With {@code marlin.chat.retention} set, messages older than it
 * are deleted every {@code marlin.chat.purge-every}.
 */
public final class Chat implements Lifecycle {

    /** The presence room of a conversation: {@code chat:<id>}. */
    public static final String ROOM = "chat:";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.chat");
    private static final int HISTORY_PAGE = 50;
    private static final int HISTORY_MAX = 100;
    private static final int ROOMS_ON_OPEN = 500;
    private static final long TYPING_EVERY_MS = 3_000;
    private static final int MAX_ATTACHMENTS = 10;
    private static final int MAX_EMOJIS = 20;
    private static final int MAX_PINS = 10;
    private static final int SEARCH_PAGE = 20;
    private static final int SEARCH_MAX = 50;
    private static final int REPORTS_MAX = 200;
    private static final int PURGE_BATCH = 1_000;
    private static final Duration UNSENT_KEPT = Duration.ofHours(24);
    /** Who's calling from the chat socket, where there's no request to read the caller from. */
    private static final ScopedValue<Principal> CALLER = ScopedValue.newInstance();
    private static final Duration UPLOAD_LINK_TTL = Duration.ofMinutes(15);
    private static final Set<String> SHOWN_INLINE = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");

    private final ChatStore store;
    private final Db db;
    private final Sockets sockets;
    private final Clock clock;
    private final int maxLength;
    private final int maxMembers;
    private final int syncPage;
    private final Duration editWindow;
    private final Storage storage;
    private final long maxAttachmentSize;
    private final List<String> attachmentTypes;
    private final int rate;
    private final Duration retention;
    private final Duration purgeEvery;
    private final List<MessageFilter> filters;
    private final AppEvents events;
    private final String tenantClaim;
    private final boolean encrypt;
    private final ChatPush push;
    private final Duration pushDelay;
    private final Map<String, Long> typedAt = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService purger;

    private Chat(Builder builder) {
        this.db = builder.db;
        this.store = new ChatStore(builder.db, builder.encrypt);
        this.sockets = builder.sockets;
        this.clock = builder.clock;
        this.maxLength = builder.maxLength;
        this.maxMembers = builder.maxMembers;
        this.syncPage = builder.syncPage;
        this.editWindow = builder.editWindow;
        this.storage = builder.storage;
        this.maxAttachmentSize = builder.maxAttachmentSize;
        this.attachmentTypes = builder.attachmentTypes;
        this.rate = builder.rate;
        this.retention = builder.retention;
        this.purgeEvery = builder.purgeEvery;
        this.filters = List.copyOf(builder.filters);
        this.events = builder.events;
        this.tenantClaim = builder.tenantClaim;
        this.encrypt = builder.encrypt;
        this.push = builder.push;
        this.pushDelay = builder.pushDelay;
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
        String tenant = tenant();
        String pair = me.compareTo(other) < 0 ? me + "\n" + other : other + "\n" + me;
        String key = tenant == null ? pair : tenant + "\n" + pair;
        UUID id = db.inTransaction(tx -> {
            Optional<UUID> existing = store.direct(key);
            if (existing.isPresent()) {
                return existing.get();
            }
            unblocked(me, other);
            UUID created = Ids.uuidV7();
            Instant now = clock.instant();
            if (!store.insertDirect(created, key, me, tenant, now)) {
                return store.direct(key).orElseThrow();
            }
            store.join(created, me, Role.MEMBER, 1, now);
            store.join(created, other, Role.MEMBER, 1, now);
            emit(new ChatEvent.ConversationCreated(created, Kind.DIRECT, me, List.of(me, other)));
            db.afterCommit(() -> conversationNew(created, List.of(me, other)));
            return created;
        });
        return summary(me, id);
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
        String tenant = tenant();
        db.inTransaction(tx -> {
            Instant now = clock.instant();
            store.insertConversation(id, Kind.GROUP, title, owner, tenant, now);
            long seq = store.nextSeq(id, now);
            store.insert(ChatMessage.of(Ids.uuidV7(), id, seq, owner, null, Type.CREATED, title, null, now));
            for (String member : members) {
                store.join(id, member, member.equals(owner) ? Role.OWNER : Role.MEMBER, seq, now);
            }
            store.moveTo(id, owner, seq, seq);
            emit(new ChatEvent.ConversationCreated(id, Kind.GROUP, owner, List.copyOf(members)));
            db.afterCommit(() -> conversationNew(id, List.copyOf(members)));
            return null;
        });
        return summary(owner, id);
    }

    /** The conversations the account is in, latest activity first. */
    public List<Conversation> conversations(String account) {
        return withFiles(store.summaries(account, tenant()));
    }

    /** One conversation the account is in. */
    public Conversation conversation(String account, UUID id) {
        member(id, account);
        return summary(account, id);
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
        return summary(account, id);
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
            if (store.member(id, newcomer, null).filter(MemberRow::active).isPresent()) {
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
            emit(new ChatEvent.MemberJoined(id, newcomer, account));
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
            MemberRow them = store.member(id, target, null).filter(MemberRow::active)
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
            emit(new ChatEvent.MemberLeft(id, target, account));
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
            MemberRow them = store.member(id, target, null).filter(MemberRow::active)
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

    /**
     * Sends text, files or both over HTTP, maybe as a reply and with mentions. A retry with the same
     * {@code clientId} returns the stored message.
     */
    public ChatMessage send(String account, UUID conversationId, NewMessage message) {
        return send(account, conversationId, message.clientId(), message.text(), message.replyTo(), message.mentions(),
            message.attachments(), message.thread(), null);
    }

    /**
     * Sends text from the chat socket. The connection gets {@code message.sent} once it's stored,
     * and every member's other connections {@code message.new}. A retry with the same {@code
     * clientId} gets {@code message.sent} again, and nobody gets the message twice.
     */
    public ChatMessage send(SocketSession session, SendMessage message) {
        return as(session, () -> send(session.user().subject(), message.conversationId(), message.clientId(),
            message.text(), message.replyTo(), message.mentions(), message.attachments(), message.thread(), session));
    }

    private ChatMessage send(String account, UUID conversationId, String clientId, String text, UUID replyTo,
                             List<String> mentions, List<UUID> attachments, UUID thread, SocketSession session) {
        UUID id = conversationId(conversationId);
        String client = required(clientId, "clientId", "your own id for the message, such as a UUID, so a retry isn't"
            + " sent twice");
        if (client.length() > 64) {
            throw HttpStatusException.badRequest("clientId is " + client.length() + " characters; the most is 64.");
        }
        List<UUID> files = attachments == null ? List.of() : List.copyOf(new LinkedHashSet<>(attachments));
        boolean hasText = text != null && !text.isBlank();
        if (!hasText && files.isEmpty()) {
            throw HttpStatusException.badRequest("text is missing: send the message's text, files in attachments, or"
                + " both.");
        }
        String body = hasText ? filtered(account, id, text, mentions) : null;
        if (files.size() > MAX_ATTACHMENTS) {
            throw HttpStatusException.badRequest("A message has at most " + MAX_ATTACHMENTS + " files, and this one has "
                + files.size() + ". Send the rest in another message.");
        }
        return db.inTransaction(tx -> {
            locked(id);
            MemberRow me = member(id, account);
            Optional<ChatMessage> earlier = store.byClientId(id, account, client);
            if (earlier.isPresent()) {
                ChatMessage again = withExtras(account, List.of(earlier.get())).getFirst();
                if (session != null) {
                    db.afterCommit(() -> session.send("message.sent", new MessageSent(client, again)));
                }
                return again;
            }
            Instant now = clock.instant();
            if (me.kind() == Kind.DIRECT) {
                for (String other : store.accounts(id)) {
                    if (!other.equals(account)) {
                        unblocked(account, other);
                    }
                }
            }
            if (rate > 0) {
                int sent = store.sentSince(account, now.minus(Duration.ofMinutes(1)));
                if (sent >= rate) {
                    throw new HttpStatusException(429, "You've sent " + sent + " messages in the last minute, the most"
                        + " marlin.chat.rate allows. Wait a moment, then send again.");
                }
            }
            if (thread != null) {
                threadRoot(me, thread);
            }
            Quote quote = replyTo == null ? null : quote(id, me, replyTo);
            List<String> named = mentions(id, account, mentions);
            List<Attachment> sent = new ArrayList<>();
            for (UUID file : files) {
                AttachmentRow row = sendable(id, account, file);
                long size = row.uploaded() ? row.attachment().size() : uploadedSize(row);
                sent.add(new Attachment(file, id, row.attachment().name(), row.attachment().contentType(), size));
            }
            long seq = store.nextSeq(id, now);
            ChatMessage stored = new ChatMessage(Ids.uuidV7(), id, seq, account, client, Type.TEXT, body, null, quote,
                thread, null, false, named, List.copyOf(sent), List.of(), now, null, null);
            store.insert(stored);
            for (Attachment file : sent) {
                store.attach(file.id(), stored.id(), file.size());
            }
            if (thread == null) {
                store.moveTo(id, account, seq, seq);
            } else {
                // Replying reads the thread, not the conversation around it.
                store.replied(thread, now);
                store.readThread(id, thread, account, seq);
            }
            emit(new ChatEvent.MessageSent(id, stored));
            db.afterCommit(() -> {
                Sockets.Room members = sockets.users(store.accounts(id));
                if (session != null) {
                    session.send("message.sent", new MessageSent(client, stored));
                    members = members.except(session);
                }
                members.send("message.new", stored);
                pushToAway(id, me.kind(), account, stored);
            });
            return stored;
        });
    }

    /** After a message commits: each member with no open connection gets it through {@link ChatPush}. */
    private void pushToAway(UUID id, Kind kind, String sender, ChatMessage message) {
        if (push == null) {
            return;
        }
        try {
            String title = null;
            for (String member : store.accounts(id)) {
                if (member.equals(sender) || sockets.online(member)) {
                    continue;
                }
                if (kind == Kind.GROUP && title == null) {
                    title = summary(sender, id).title();
                }
                push.message(new ChatPushMessage(member, id, kind, title, message, message.mentions().contains(member), pushDelay));
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Couldn't notify the members who aren't connected of message " + message.id()
                + ": " + e.getMessage());
        }
    }

    /**
     * Up to {@code limit} messages (50 by default, at most 100) before seq {@code before} (the
     * latest when null), oldest first. A member sees messages from when they joined.
     */
    public List<ChatMessage> history(String account, UUID id, Long before, Integer limit) {
        return history(account, id, before, limit, null);
    }

    /**
     * Like {@link #history(String, UUID, Long, Integer)}, for the main conversation without
     * replies in threads, or with {@code thread} for the replies to that message.
     */
    public List<ChatMessage> history(String account, UUID id, Long before, Integer limit, UUID thread) {
        MemberRow me = member(id, account);
        int size = limit == null ? HISTORY_PAGE : limit;
        if (size < 1 || size > HISTORY_MAX) {
            throw HttpStatusException.badRequest("limit is " + size + "; ask for 1 to " + HISTORY_MAX + " messages.");
        }
        if (thread != null) {
            threadRoot(me, thread);
        }
        return withExtras(account, store.history(account, id, me.visibleFrom(),
            before == null ? me.lastSeq() + 1 : before, size, thread));
    }

    /**
     * Changes the text of a message the account sent, within {@code marlin.chat.edit-window} (15
     * minutes by default). The earlier text is kept for moderators, and members get {@code
     * message.edited}.
     */
    public ChatMessage edit(String account, UUID id, UUID messageId, EditMessage edit) {
        String text = edit.text();
        if (text == null || text.isBlank()) {
            throw HttpStatusException.badRequest("text is missing: send the message's new text. To remove a message,"
                + " delete it.");
        }
        String body = filtered(account, id, text, edit.mentions());
        db.inTransaction(tx -> {
            MemberRow me = member(id, account);
            store.lockMessage(messageId);
            ChatMessage message = visible(me, messageId);
            if (message.type() != Type.TEXT) {
                throw HttpStatusException.badRequest("Notes about the conversation can't be edited.");
            }
            if (!message.sender().equals(account)) {
                throw new HttpStatusException(403, "Only the sender edits a message.");
            }
            if (message.deletedAt() != null) {
                throw HttpStatusException.conflict("The message was deleted, so it can't be edited.");
            }
            Instant now = clock.instant();
            if (now.isAfter(message.createdAt().plus(editWindow))) {
                throw new HttpStatusException(403, "Messages can be edited for " + human(editWindow) + " after they're"
                    + " sent (marlin.chat.edit-window), and this one was sent " + human(Duration.between(
                    message.createdAt(), now)) + " ago.");
            }
            List<String> named = mentions(id, account, edit.mentions());
            if (body.equals(message.text()) && named.equals(message.mentions())) {
                return null;
            }
            store.keepVersion(messageId, message.text(), now);
            store.edit(messageId, body, named, now);
            MessageEdited edited = new MessageEdited(id, messageId, message.seq(), body, named, now);
            emit(new ChatEvent.MessageEdited(id, edited));
            db.afterCommit(() -> sockets.users(store.accounts(id)).send("message.edited", edited));
            return null;
        });
        return message(account, id, messageId);
    }

    /**
     * Deletes a message for everyone: its text, mentions, reactions and files go, and a placeholder
     * keeps its seq. The sender can within {@code marlin.chat.edit-window}, and a group's owner and
     * admins can at any time. Members get {@code message.deleted}.
     */
    public void delete(String account, UUID id, UUID messageId) {
        db.inTransaction(tx -> {
            MemberRow me = member(id, account);
            store.lockMessage(messageId);
            ChatMessage message = visible(me, messageId);
            if (message.type() != Type.TEXT) {
                throw HttpStatusException.badRequest("Notes about the conversation can't be deleted.");
            }
            if (message.deletedAt() != null) {
                return null;
            }
            Instant now = clock.instant();
            boolean sender = message.sender().equals(account);
            boolean manager = me.kind() == Kind.GROUP && me.role() != Role.MEMBER;
            if (!manager && !(sender && !now.isAfter(message.createdAt().plus(editWindow)))) {
                throw new HttpStatusException(403, sender
                    ? "Messages can be deleted for everyone for " + human(editWindow) + " after they're sent"
                        + " (marlin.chat.edit-window). Delete it for yourself instead: POST"
                        + " /chat/conversations/" + id + "/messages/" + messageId + "/hide."
                    : "Only the sender, or the group's owner and admins, delete a message for everyone.");
            }
            deleteForEveryone(id, message, account, now);
            return null;
        });
    }

    /** Deletes a message the caller locked: its text goes, its seq stays, and its files after the commit. */
    private void deleteForEveryone(UUID id, ChatMessage message, String by, Instant now) {
        UUID messageId = message.id();
        store.keepVersion(messageId, message.text(), now);
        boolean wasPinned = store.unpin(id, messageId);
        store.delete(messageId, now);
        List<String> files = store.detach(messageId);
        MessageDeleted deleted = new MessageDeleted(id, messageId, message.seq(), by, now);
        emit(new ChatEvent.MessageDeleted(id, deleted));
        db.afterCommit(() -> {
            Sockets.Room members = sockets.users(store.accounts(id));
            if (wasPinned) {
                members.send("message.pinned", new PinChanged(id, messageId, false, by));
            }
            members.send("message.deleted", deleted);
            files.forEach(this::deleteFile);
        });
    }

    /** Deletes a message for the account only; its other connections get {@code message.hidden}. */
    public void hide(String account, UUID id, UUID messageId) {
        db.inTransaction(tx -> {
            MemberRow me = member(id, account);
            visible(me, messageId);
            if (store.hide(id, messageId, account)) {
                db.afterCommit(() -> sockets.user(account).send("message.hidden", new MessageHidden(id, messageId)));
            }
            return null;
        });
    }

    /** Adds the account's reaction to a message; members get {@code message.reaction}. */
    public void react(String account, UUID id, UUID messageId, NewReaction reaction) {
        String emoji = emoji(reaction.emoji());
        db.inTransaction(tx -> {
            MemberRow me = member(id, account);
            ChatMessage message = reactable(me, messageId);
            if (store.emojis(messageId, account) >= MAX_EMOJIS) {
                throw HttpStatusException.conflict("You've reacted to this message with " + MAX_EMOJIS + " emoji, the"
                    + " most. Take one back first.");
            }
            if (store.react(messageId, account, emoji, clock.instant())) {
                reacted(id, message, account, emoji, true);
            }
            return null;
        });
    }

    /** Takes back the account's reaction; members get {@code message.reaction}. */
    public void unreact(String account, UUID id, UUID messageId, String emoji) {
        String taken = emoji(emoji);
        db.inTransaction(tx -> {
            MemberRow me = member(id, account);
            ChatMessage message = visible(me, messageId);
            if (store.unreact(messageId, account, taken)) {
                reacted(id, message, account, taken, false);
            }
            return null;
        });
    }

    private void reacted(UUID id, ChatMessage message, String account, String emoji, boolean added) {
        store.touch(message.id());
        ReactionChanged changed = new ReactionChanged(id, message.id(), message.seq(), account, emoji, added,
            store.reactions(message.id(), emoji));
        emit(new ChatEvent.Reacted(id, changed));
        db.afterCommit(() -> sockets.users(store.accounts(id)).send("message.reaction", changed));
    }

    // Attachments

    /**
     * Stores a file uploaded through the app, to send in a message by its id. Its size and type
     * are checked against {@code marlin.chat.attachments.max-size} and {@code types}.
     */
    public Attachment upload(String account, UUID id, Upload file) {
        member(id, account);
        String type = sendableType(file.contentType());
        checkSize(file.size());
        UUID attachmentId = Ids.uuidV7();
        String key = key(id, attachmentId);
        StoredObject stored = storage().put(key, file);
        Attachment attachment = new Attachment(attachmentId, id, name(file.filename()), type, stored.size());
        try {
            db.inTransaction(tx -> {
                member(id, account);
                store.insertAttachment(attachment, account, key, true, clock.instant());
                return null;
            });
        } catch (RuntimeException e) {
            deleteFile(key);
            throw e;
        }
        return attachment;
    }

    /**
     * A signed link to upload a file straight to storage, without it passing through the app, then
     * send it in a message by its id. Needs storage that signs links: S3, or local with a signing
     * key.
     */
    public AttachmentUpload uploadLink(String account, UUID id, NewAttachment file) {
        member(id, account);
        String type = sendableType(file.contentType());
        checkSize(file.size());
        UUID attachmentId = Ids.uuidV7();
        String key = key(id, attachmentId);
        PresignedUpload link;
        try {
            link = storage().uploadUrl(key, type, UPLOAD_LINK_TTL);
        } catch (StorageException e) {
            throw new HttpStatusException(503, e.getMessage() + " Until then, upload files through the app: POST"
                + " /chat/conversations/" + id + "/attachments.");
        }
        Attachment attachment = new Attachment(attachmentId, id, name(file.name()), type, file.size());
        db.inTransaction(tx -> {
            member(id, account);
            store.insertAttachment(attachment, account, key, false, clock.instant());
            return null;
        });
        return new AttachmentUpload(attachment, link);
    }

    /**
     * A file sent in the conversation, for a member who can see its message; before it's sent, only
     * for whoever uploaded it. Images are shown in the browser; other files download.
     */
    public Download download(String account, UUID id, UUID attachmentId) {
        MemberRow me = member(id, account);
        AttachmentRow row = store.attachment(id, attachmentId)
            .filter(a -> a.messageId() == null ? a.uploader().equals(account)
                : store.message(id, a.messageId()).filter(m -> m.seq() >= me.visibleFrom()).isPresent())
            .orElseThrow(() -> HttpStatusException.notFound("There's no file " + attachmentId + " in this conversation."));
        Download download = storage().download(row.key()).contentType(row.attachment().contentType())
            .filename(row.attachment().name());
        return SHOWN_INLINE.contains(row.attachment().contentType()) ? download.inline() : download;
    }

    /**
     * The account's devices have received the conversation up to {@code upTo.seq()}. Senders whose
     * messages every other member now has get {@code message.delivered}.
     */
    public void delivered(String account, UpTo upTo) {
        moved(account, upTo, false);
    }

    /** {@link #delivered(String, UpTo)} from the chat socket. */
    public void delivered(SocketSession session, UpTo upTo) {
        as(session, () -> {
            moved(session.user().subject(), upTo, false);
            return null;
        });
    }

    /**
     * The account has read the conversation up to {@code upTo.seq()}, which also delivers it. Its
     * other connections get {@code conversation.read}, and senders whose messages every other member
     * has now read get {@code message.read}, unless the account hides its reads.
     */
    public void read(String account, UpTo upTo) {
        moved(account, upTo, true);
    }

    /** {@link #read(String, UpTo)} from the chat socket. */
    public void read(SocketSession session, UpTo upTo) {
        as(session, () -> {
            moved(session.user().subject(), upTo, true);
            return null;
        });
    }

    private void moved(String account, UpTo upTo, boolean read) {
        UUID id = conversationId(upTo.conversationId());
        if (upTo.seq() < 0) {
            throw HttpStatusException.badRequest("seq is " + upTo.seq() + "; send the highest seq received or read.");
        }
        if (upTo.thread() != null) {
            if (read) {
                readThread(account, id, upTo.thread(), upTo.seq());
            }
            return;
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
                long unread = store.unread(id, readTo);
                sends.add(() -> sockets.user(account).send("conversation.read", new ConversationRead(id, readTo, unread)));
                if (unread == 0 && push != null) {
                    sends.add(() -> {
                        try {
                            push.read(account, id);
                        } catch (RuntimeException e) {
                            LOG.log(System.Logger.Level.WARNING, "Couldn't withdraw the notifications of conversation " + id
                                + ": " + e.getMessage());
                        }
                    });
                }
                emit(new ChatEvent.MessageRead(id, account, readTo, null));
            }
            if (delivered > me.deliveredUpTo()) {
                emit(new ChatEvent.MessageDelivered(id, account, delivered));
            }
            db.afterCommit(() -> sends.forEach(Runnable::run));
            return null;
        });
    }

    /** Moves the account's read number for a thread; its own connections get {@code thread.read}. */
    private void readThread(String account, UUID id, UUID thread, long seq) {
        db.inTransaction(tx -> {
            MemberRow me = member(id, account);
            threadRoot(me, thread);
            long upTo = Math.min(seq, me.lastSeq());
            if (store.readThread(id, thread, account, upTo)) {
                emit(new ChatEvent.MessageRead(id, account, upTo, thread));
                db.afterCommit(() -> sockets.user(account).send("thread.read", new ThreadRead(id, thread, upTo)));
            }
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
            return new ChatSync(withFiles(store.summaries(account, tenant())), List.of(), List.of(),
                new Cursor(horizon, null, null).encode(), false);
        }
        Cursor from = Cursor.decode(cursor);
        String tenant = tenant();
        String horizon;
        List<Conversation> conversations;
        List<UUID> hidden;
        if (from.after() == null) {
            // Taken before reading, so the next sync starts where this one can't have missed anything.
            horizon = store.horizon();
            conversations = withFiles(store.changedSummaries(account, from.since(), tenant));
            hidden = store.hiddenSince(account, from.since(), tenant);
        } else {
            horizon = from.horizon();
            conversations = List.of();
            hidden = List.of();
        }
        List<ChatStore.Changed> rows = store.changedMessages(account, from.since(), from.after(), syncPage + 1,
            tenant);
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
        return new ChatSync(conversations, withExtras(account, page.stream().map(ChatStore.Changed::message).toList()),
            hidden, next.encode(), more);
    }

    // Search

    /**
     * Up to {@code limit} messages (20 by default, at most 50) with {@code query}'s words, newest
     * first, from the account's conversations or one of them. Quoted phrases, {@code or} and
     * {@code -word} work as in a web search. Off when messages are kept encrypted.
     */
    public List<ChatMessage> search(String account, String query, UUID conversationId, Integer limit) {
        if (encrypt) {
            throw HttpStatusException.badRequest("Search is off: messages are kept encrypted (marlin.chat.encrypt), so"
                + " the database can't read them. Search the messages on the device instead.");
        }
        String words = required(query, "q", "the words to search for");
        if (words.length() > 200) {
            throw HttpStatusException.badRequest("q is " + words.length() + " characters; the most is 200.");
        }
        int size = limit == null ? SEARCH_PAGE : limit;
        if (size < 1 || size > SEARCH_MAX) {
            throw HttpStatusException.badRequest("limit is " + size + "; ask for 1 to " + SEARCH_MAX + " messages.");
        }
        if (conversationId != null) {
            member(conversationId, account);
        }
        return withExtras(account, store.search(account, words, conversationId, size, tenant()));
    }

    // Pins

    /**
     * Pins a message to the top of the conversation: a group's owner and admins can, and both
     * members of a direct conversation. Members get {@code message.pinned} and a note.
     */
    public void pin(String account, UUID id, UUID messageId) {
        db.inTransaction(tx -> {
            locked(id);
            MemberRow me = pinner(id, account);
            ChatMessage message = visible(me, messageId);
            if (message.type() != Type.TEXT || message.deletedAt() != null) {
                throw HttpStatusException.badRequest("Only messages members sent, and not deleted ones, can be pinned.");
            }
            if (store.pinnedOf(List.of(messageId)).contains(messageId)) {
                return null;
            }
            int pins = store.pinCount(id);
            if (pins >= MAX_PINS) {
                throw HttpStatusException.conflict("The conversation has " + pins + " pinned messages, the most. Unpin"
                    + " one first: DELETE /chat/conversations/" + id + "/messages/<messageId>/pin.");
            }
            Instant now = clock.instant();
            store.pin(id, messageId, account, now);
            store.touch(messageId);
            long seq = store.nextSeq(id, now);
            ChatMessage note = new ChatMessage(Ids.uuidV7(), id, seq, account, null, Type.PINNED, null, null,
                quote(id, me, messageId), null, null, false, List.of(), List.of(), List.of(), now, null, null);
            store.insert(note);
            pinChanged(new PinChanged(id, messageId, true, account), note);
            return null;
        });
    }

    /** Unpins a message; whoever can pin can unpin. Members get {@code message.pinned}. */
    public void unpin(String account, UUID id, UUID messageId) {
        db.inTransaction(tx -> {
            locked(id);
            MemberRow me = pinner(id, account);
            visible(me, messageId);
            if (store.unpin(id, messageId)) {
                store.touch(messageId);
                pinChanged(new PinChanged(id, messageId, false, account), null);
            }
            return null;
        });
    }

    /** The conversation's pinned messages, latest pinned first. */
    public List<Pin> pins(String account, UUID id) {
        MemberRow me = member(id, account);
        List<ChatStore.PinRow> rows = store.pins(id);
        List<ChatMessage> messages = withExtras(account, rows.stream().map(row -> store.message(id, row.messageId())
            .orElseThrow()).toList());
        List<Pin> pins = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if (messages.get(i).seq() >= me.visibleFrom()) {
                pins.add(new Pin(messages.get(i), rows.get(i).pinnedBy(), rows.get(i).pinnedAt()));
            }
        }
        return pins;
    }

    private void pinChanged(PinChanged changed, ChatMessage note) {
        emit(new ChatEvent.Pinned(changed.conversationId(), changed));
        db.afterCommit(() -> {
            Sockets.Room members = sockets.users(store.accounts(changed.conversationId()));
            if (note != null) {
                members.send("message.new", note);
            }
            members.send("message.pinned", changed);
        });
    }

    private MemberRow pinner(UUID id, String account) {
        MemberRow me = member(id, account);
        if (me.kind() == Kind.GROUP && me.role() == Role.MEMBER) {
            throw new HttpStatusException(403, "Only the group's owner and admins pin messages.");
        }
        return me;
    }

    // Blocks

    /**
     * Blocks an account: neither can start a direct conversation with the other or send in the one
     * they have, and typing isn't passed on. Groups they share aren't affected.
     */
    public Block block(String account, NewBlock block) {
        String blocked = required(block.account(), "account", "the account to block");
        if (blocked.equals(account)) {
            throw HttpStatusException.badRequest("You can't block your own account.");
        }
        db.inTransaction(tx -> store.block(account, blocked, clock.instant()));
        return store.blocked(account).stream().filter(b -> b.account().equals(blocked)).findFirst().orElseThrow();
    }

    /** Unblocks an account. */
    public void unblock(String account, String blocked) {
        String target = required(blocked, "account", "the account to unblock");
        db.inTransaction(tx -> store.unblock(account, target));
    }

    /** The accounts the account blocked, latest first. */
    public List<Block> blocks(String account) {
        return store.blocked(account);
    }

    /** Refuses a direct message either way between two accounts when one blocked the other. */
    private void unblocked(String me, String them) {
        if (store.blocks(me, them)) {
            throw new HttpStatusException(403, "You've blocked " + them + ". Unblock them to send: DELETE /chat/blocks/"
                + them + ".");
        }
        if (store.blocks(them, me)) {
            throw new HttpStatusException(403, them + " doesn't take messages from you.");
        }
    }

    // Reports

    /**
     * Reports a message to the app's moderators, keeping its text as it is now. Reporting a message
     * again returns the first report.
     */
    public Report report(String account, UUID id, UUID messageId, NewReport report) {
        String reason = report == null || report.reason() == null || report.reason().isBlank() ? null
            : report.reason().strip();
        if (reason != null && reason.length() > 500) {
            throw HttpStatusException.badRequest("reason is " + reason.length() + " characters; the most is 500.");
        }
        return db.inTransaction(tx -> {
            MemberRow me = member(id, account);
            ChatMessage message = visible(me, messageId);
            if (message.type() != Type.TEXT) {
                throw HttpStatusException.badRequest("Notes about the conversation can't be reported.");
            }
            if (message.sender().equals(account)) {
                throw HttpStatusException.badRequest("That's your own message: delete it instead of reporting it.");
            }
            Optional<Report> earlier = store.report(messageId, account);
            if (earlier.isPresent()) {
                return earlier.get();
            }
            Report made = new Report(Ids.uuidV7(), id, messageId, account, reason, message.sender(), message.text(),
                clock.instant(), null, null, null);
            if (!store.report(made)) {
                return store.report(messageId, account).orElseThrow();
            }
            emit(new ChatEvent.Reported(id, made));
            return made;
        });
    }

    /**
     * Reports for moderators, oldest first: open ones, or with {@code open} false every one. Each
     * has the message as it is now and its earlier texts. The caller must be a moderator; the
     * controller {@code marlin add chat} writes allows the {@code admin} role.
     */
    public List<ReportView> reports(Boolean open, Integer limit) {
        int size = limit == null ? REPORTS_MAX : limit;
        if (size < 1 || size > REPORTS_MAX) {
            throw HttpStatusException.badRequest("limit is " + size + "; ask for 1 to " + REPORTS_MAX + " reports.");
        }
        return store.reports(open == null || open, size, tenant()).stream().map(this::view).toList();
    }

    /**
     * A page of reports for moderators, such as the admin screen's: open ones oldest first, or
     * with {@code open} false the resolved ones and with null every one, newest first. The caller
     * must be a moderator.
     *
     * @param limit how many, 1 to 200
     * @param after the {@code next} of the page before, or null for the first
     */
    public ReportPage reportPage(Boolean open, int limit, String after) {
        if (limit < 1 || limit > REPORTS_MAX) {
            throw HttpStatusException.badRequest("limit is " + limit + "; ask for 1 to " + REPORTS_MAX + " reports.");
        }
        Instant afterAt = null;
        UUID afterId = null;
        if (after != null) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(after), StandardCharsets.UTF_8).split("\\|", 2);
                afterAt = Instant.parse(parts[0]);
                afterId = UUID.fromString(parts[1]);
            } catch (RuntimeException e) {
                throw HttpStatusException.badRequest("after isn't the next of a page of reports. Pass the page's next as"
                    + " it came, or leave it out for the first page.");
            }
        }
        List<Report> rows = store.reportPage(open, afterAt, afterId, limit + 1, tenant());
        List<Report> page = rows.subList(0, Math.min(rows.size(), limit));
        String next = null;
        if (rows.size() > limit) {
            Report last = page.getLast();
            next = Base64.getUrlEncoder().withoutPadding().encodeToString((last.createdAt() + "|" + last.id())
                .getBytes(StandardCharsets.UTF_8));
        }
        return new ReportPage(page.stream().map(this::view).toList(), next);
    }

    /** One report with the message as it is now and its earlier texts, for a moderator. */
    public Optional<ReportView> reportById(UUID reportId) {
        return store.reportById(reportId, tenant()).map(this::view);
    }

    /**
     * Closes a report with what the moderator did, and with {@code deleteMessage} deletes the
     * message for everyone, at any time.
     */
    public ReportView resolve(String moderator, UUID reportId, ResolveReport resolve) {
        String resolution = required(resolve.resolution(), "resolution", "what was done, such as \"warned the"
            + " sender\"");
        String tenant = tenant();
        Report resolved = db.inTransaction(tx -> {
            Report report = store.reportById(reportId, tenant)
                .orElseThrow(() -> HttpStatusException.notFound("There's no report " + reportId + "."));
            if (report.resolvedAt() != null) {
                throw HttpStatusException.conflict("Report " + reportId + " was resolved by " + report.resolvedBy()
                    + ": " + report.resolution());
            }
            Instant now = clock.instant();
            if (resolve.deleteMessage()) {
                store.lockMessage(report.messageId());
                store.message(report.conversationId(), report.messageId()).filter(m -> m.deletedAt() == null)
                    .ifPresent(m -> deleteForEveryone(report.conversationId(), m, moderator, now));
            }
            store.resolve(reportId, moderator, resolution, now);
            return store.reportById(reportId, tenant).orElseThrow();
        });
        return view(resolved);
    }

    private ReportView view(Report report) {
        ChatMessage message = store.message(report.conversationId(), report.messageId())
            .map(m -> withExtras(report.reporter(), List.of(m)).getFirst()).orElse(null);
        return new ReportView(report, message, store.versions(report.messageId()));
    }

    // Keeping and forgetting

    /**
     * Deletes messages older than {@code marlin.chat.retention}, with their files, and files
     * uploaded a day ago and never sent. It runs every {@code marlin.chat.purge-every} on its own,
     * on one instance at a time; call it to run it now.
     *
     * @return how many messages it deleted
     */
    public int purge() {
        Instant now = clock.instant();
        int total = 0;
        while (true) {
            int[] deleted = {0};
            List<String> keys = db.inTransaction(tx -> {
                if (!store.purgeLock()) {
                    return null;
                }
                List<String> gone = new ArrayList<>(store.purgeUnsent(now.minus(UNSENT_KEPT)));
                if (retention != null) {
                    gone.addAll(store.purgeMessages(now.minus(retention), PURGE_BATCH, deleted));
                }
                return gone;
            });
            if (keys == null) {
                return total;
            }
            if (storage != null) {
                keys.forEach(this::deleteFile);
            }
            total += deleted[0];
            if (deleted[0] < PURGE_BATCH) {
                return total;
            }
        }
    }

    /**
     * Removes an account from the chat, such as when it's deleted: the text of its messages and
     * their earlier versions (each message stays as a deleted placeholder, so the others'
     * conversations keep their order), its reactions, blocks, settings and files. It leaves its
     * groups, handing over any it owns, and its direct conversations.
     */
    public void forget(String account) {
        String who = required(account, "account", "the account to forget");
        List<String> files = db.inTransaction(tx -> {
            Instant now = clock.instant();
            for (MemberRow row : store.memberships(who)) {
                store.lock(row.conversationId());
                if (row.kind() == Kind.GROUP) {
                    leave(row);
                } else {
                    store.leave(row.conversationId(), who, now);
                }
            }
            return store.forget(who, now);
        });
        if (storage != null) {
            files.forEach(this::deleteFile);
        }
    }

    /** Starts purging every {@code marlin.chat.purge-every}, unless it's 0. */
    @Override
    public void onStart() {
        if (purgeEvery.isZero()) {
            return;
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual()
            .name("marlin-chat-purge").factory());
        long every = purgeEvery.toMillis();
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                purge();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't purge old chat messages: " + e.getMessage());
            }
        }, every, every, TimeUnit.MILLISECONDS);
        purger = scheduler;
    }

    @Override
    public void onStop() {
        ScheduledExecutorService scheduler = purger;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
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
        as(session, () -> {
            for (UUID id : store.ids(session.user().subject(), ROOMS_ON_OPEN, tenant())) {
                session.join(ROOM + id);
            }
            return null;
        });
    }

    /** Joins the connection to one conversation's presence room, such as after {@code conversation.new}. */
    public void join(SocketSession session, InConversation conversation) {
        UUID id = conversationId(conversation.conversationId());
        as(session, () -> member(id, session.user().subject()));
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
        MemberRow me = as(session, () -> member(id, account));
        typedAt.put(key, now);
        List<String> others = store.accounts(id).stream().filter(a -> !a.equals(account)).toList();
        if (me.kind() == Kind.DIRECT && others.stream().anyMatch(other -> store.blocks(account, other)
            || store.blocks(other, account))) {
            return;
        }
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

    /**
     * The caller's tenant, from its {@code marlin.chat.tenant-claim} claim; null without one set, or
     * when the app calls outside a request, which sees every tenant.
     */
    private String tenant() {
        if (tenantClaim == null) {
            return null;
        }
        Principal caller = CALLER.isBound() ? CALLER.get()
            : RequestScope.find().flatMap(Principal::current).orElse(null);
        if (caller == null) {
            return null;
        }
        Object tenant = caller.claims().get(tenantClaim);
        if (tenant == null || String.valueOf(tenant).isBlank()) {
            throw new HttpStatusException(403, "Your sign-in has no '" + tenantClaim + "' claim, and the chat keeps each"
                + " tenant's conversations apart (marlin.chat.tenant-claim). Sign in with a token that names the"
                + " tenant.");
        }
        return String.valueOf(tenant);
    }

    /** Runs socket work as the connection's caller, so {@link #tenant} finds it. */
    private <T> T as(SocketSession session, java.util.function.Supplier<T> work) {
        return ScopedValue.where(CALLER, session.user()).call(work::get);
    }

    private void emit(ChatEvent event) {
        if (events != null) {
            events.emit(event);
        }
    }

    /** The text the filters leave, checked for length. */
    private String filtered(String account, UUID id, String text, List<String> mentions) {
        String current = text;
        List<String> named = mentions == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(mentions));
        for (MessageFilter filter : filters) {
            switch (filter.check(new MessageFilter.Draft(account, id, current, named))) {
                case MessageFilter.Accept accept -> {
                }
                case MessageFilter.Replace replace -> current = replace.text();
                case MessageFilter.Reject reject -> throw HttpStatusException.badRequest(reject.reason());
            }
        }
        if (current.isBlank()) {
            throw HttpStatusException.badRequest("Nothing is left of the text once the app's message filters ran."
                + " Change the text and send it again.");
        }
        checkLength(current);
        return current;
    }

    /** The first message of a thread: visible, sent by a member, not deleted and not itself a reply. */
    private ChatMessage threadRoot(MemberRow me, UUID thread) {
        ChatMessage root = store.message(me.conversationId(), thread).filter(m -> m.seq() >= me.visibleFrom())
            .orElseThrow(() -> HttpStatusException.notFound("There's no message " + thread + " in this conversation to"
                + " reply to in a thread."));
        if (root.thread() != null) {
            throw HttpStatusException.badRequest("Message " + thread + " is a reply in a thread. Send replies to the"
                + " thread's first message: thread " + root.thread() + ".");
        }
        if (root.type() != Type.TEXT) {
            throw HttpStatusException.badRequest("Notes about the conversation can't have threads.");
        }
        return root;
    }

    private Conversation summary(String account, UUID id) {
        return withFiles(List.of(store.summary(account, id).orElseThrow())).getFirst();
    }

    /** Adds the files of each conversation's last message, for previews such as "Photo". */
    private List<Conversation> withFiles(List<Conversation> conversations) {
        List<UUID> ids = conversations.stream().map(Conversation::lastMessage).filter(Objects::nonNull)
            .map(ChatMessage::id).toList();
        if (ids.isEmpty()) {
            return conversations;
        }
        Map<UUID, List<Attachment>> files = store.attachmentsOf(ids);
        return conversations.stream().map(c -> c.lastMessage() == null || !files.containsKey(c.lastMessage().id()) ? c
            : c.withLastMessage(c.lastMessage().withExtras(files.get(c.lastMessage().id()), List.of()))).toList();
    }

    /** Adds files and reactions, as {@code reader} sees them, to messages. */
    private List<ChatMessage> withExtras(String reader, List<ChatMessage> messages) {
        List<UUID> ids = messages.stream().filter(m -> m.type() == Type.TEXT).map(ChatMessage::id).toList();
        if (ids.isEmpty()) {
            return messages;
        }
        Map<UUID, List<Attachment>> files = store.attachmentsOf(ids);
        Map<UUID, List<Reaction>> reactions = store.reactionsOf(ids, reader);
        Set<UUID> pinned = store.pinnedOf(ids);
        List<UUID> roots = messages.stream().filter(m -> m.replies() != null).map(ChatMessage::id).toList();
        Map<UUID, Long> unread = roots.isEmpty() ? Map.of() : store.threadUnread(roots, reader);
        return messages.stream().map(m -> m.withExtras(files.getOrDefault(m.id(), List.of()),
            reactions.getOrDefault(m.id(), List.of())).withThread(m.replies() == null ? null
            : new ThreadInfo(m.replies().replies(), m.replies().lastReplyAt(), unread.getOrDefault(m.id(), 0L)),
            pinned.contains(m.id()))).toList();
    }

    private ChatMessage message(String account, UUID id, UUID messageId) {
        return withExtras(account, List.of(store.message(id, messageId).orElseThrow())).getFirst();
    }

    /** A message the member can see, or a 404. */
    private ChatMessage visible(MemberRow me, UUID messageId) {
        if (messageId == null) {
            throw HttpStatusException.badRequest("messageId is missing: send the message's id.");
        }
        return store.message(me.conversationId(), messageId).filter(m -> m.seq() >= me.visibleFrom())
            .orElseThrow(() -> HttpStatusException.notFound("There's no message " + messageId + " in this conversation."));
    }

    private ChatMessage reactable(MemberRow me, UUID messageId) {
        ChatMessage message = visible(me, messageId);
        if (message.type() != Type.TEXT) {
            throw HttpStatusException.badRequest("Notes about the conversation can't have reactions.");
        }
        if (message.deletedAt() != null) {
            throw HttpStatusException.conflict("The message was deleted, so it can't have reactions.");
        }
        return message;
    }

    private Quote quote(UUID id, MemberRow me, UUID replyTo) {
        ChatMessage quoted = store.message(id, replyTo).filter(m -> m.seq() >= me.visibleFrom())
            .orElseThrow(() -> HttpStatusException.notFound("There's no message " + replyTo + " in this conversation to"
                + " reply to."));
        String text = quoted.text() == null ? null : quoted.text().substring(0, Math.min(200, quoted.text().length()));
        return new Quote(quoted.id(), quoted.seq(), quoted.sender(), text, quoted.deletedAt() != null);
    }

    /** The members a message mentions, each once; every one must be a member now. */
    private List<String> mentions(UUID id, String account, List<String> mentions) {
        if (mentions == null || mentions.isEmpty()) {
            return List.of();
        }
        Set<String> members = new LinkedHashSet<>(store.accounts(id));
        Set<String> named = new LinkedHashSet<>();
        for (String mention : mentions) {
            String member = required(mention, "mentions", "each mentioned member's account");
            if (!members.contains(member)) {
                throw HttpStatusException.badRequest(member + " isn't a member of this conversation, so the message can't"
                    + " mention them.");
            }
            named.add(member);
        }
        return List.copyOf(named);
    }

    /** A file the account uploaded to this conversation and hasn't sent yet. */
    private AttachmentRow sendable(UUID id, String account, UUID file) {
        if (file == null) {
            throw HttpStatusException.badRequest("attachments has an empty id: send the id each upload gave.");
        }
        AttachmentRow row = store.attachment(id, file).filter(a -> a.uploader().equals(account))
            .orElseThrow(() -> HttpStatusException.notFound("There's no file " + file + " in this conversation. Upload it"
                + " first: POST /chat/conversations/" + id + "/attachments."));
        if (row.messageId() != null) {
            throw HttpStatusException.conflict("File " + file + " is already in a message. Upload it again to send it"
                + " twice.");
        }
        return row;
    }

    /** The size of a file uploaded with a signed link, checked now that it's there. */
    private long uploadedSize(AttachmentRow row) {
        StoredObject object = storage().stat(row.key()).orElseThrow(() -> HttpStatusException.conflict("File "
            + row.attachment().id() + " hasn't been uploaded yet: send it to its upload link first, then the message."));
        if (object.size() > maxAttachmentSize) {
            deleteFile(row.key());
            throw HttpStatusException.badRequest("File " + row.attachment().id() + " is " + bytes(object.size())
                + "; the most is " + bytes(maxAttachmentSize) + " (marlin.chat.attachments.max-size).");
        }
        return object.size();
    }

    private String sendableType(String contentType) {
        String type = contentType == null ? "" : contentType.split(";", 2)[0].strip().toLowerCase(java.util.Locale.ROOT);
        for (String allowed : attachmentTypes) {
            if (allowed.equals(type) || allowed.endsWith("/*") && type.startsWith(allowed.substring(0,
                allowed.length() - 1))) {
                return type;
            }
        }
        throw HttpStatusException.badRequest("Files of type " + (type.isEmpty() ? "(none)" : type) + " can't be sent"
            + " here. marlin.chat.attachments.types allows " + String.join(", ", attachmentTypes) + ".");
    }

    private void checkSize(long size) {
        if (size > maxAttachmentSize) {
            throw HttpStatusException.badRequest("The file is " + bytes(size) + "; the most is " + bytes(maxAttachmentSize)
                + " (marlin.chat.attachments.max-size).");
        }
    }

    private void checkLength(String text) {
        if (text.length() > maxLength) {
            throw HttpStatusException.badRequest("The text is " + text.length() + " characters; the most is " + maxLength
                + " (marlin.chat.max-length).");
        }
    }

    private Storage storage() {
        if (storage == null) {
            throw new HttpStatusException(503, "Chat has no storage for files. Pass one to Chat.builder(db, sockets)"
                + ".storage(storage), from StorageModule (marlin add storage).");
        }
        return storage;
    }

    private void deleteFile(String key) {
        try {
            storage().delete(key);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Couldn't delete chat file " + key + ": " + e.getMessage());
        }
    }

    private static String key(UUID conversationId, UUID attachmentId) {
        return "chat/" + conversationId + "/" + attachmentId;
    }

    private static String name(String filename) {
        String name = filename == null || filename.isBlank() ? "file" : filename.strip();
        return name.length() > 255 ? name.substring(name.length() - 255) : name;
    }

    private static String emoji(String emoji) {
        String text = required(emoji, "emoji", "the emoji to react with");
        if (text.length() > 32 || text.chars().anyMatch(Character::isWhitespace)) {
            throw HttpStatusException.badRequest("emoji is one emoji or short code, up to 32 characters without spaces.");
        }
        return text;
    }

    private static String bytes(long size) {
        if (size >= 1 << 20) {
            return String.format(java.util.Locale.ROOT, "%.1f MB", size / (double) (1 << 20)).replace(".0 ", " ");
        }
        return size >= 1 << 10 ? (size >> 10) + " KB" : size + " bytes";
    }

    private static String human(Duration duration) {
        long minutes = duration.toMinutes();
        if (minutes < 1) {
            return duration.toSeconds() + " seconds";
        }
        if (minutes < 120) {
            return minutes + (minutes == 1 ? " minute" : " minutes");
        }
        long hours = duration.toHours();
        return hours < 48 ? hours + " hours" : duration.toDays() + " days";
    }

    private void leave(UUID id, String account) {
        leave(group(id, account));
    }

    private void leave(MemberRow me) {
        UUID id = me.conversationId();
        String account = me.account();
        Instant now = clock.instant();
        note(id, account, Type.LEFT, null, account, now);
        store.leave(id, account, now);
        if (me.role() == Role.OWNER) {
            store.successor(id, account).ifPresent(next -> {
                store.role(id, next, Role.OWNER);
                note(id, account, Type.ROLE, Role.OWNER.name(), next, now);
            });
        }
        emit(new ChatEvent.MemberLeft(id, account, account));
        db.afterCommit(() -> sockets.user(account).send("conversation.left", new ConversationLeft(id)));
    }

    /** Writes a note of what happened, as the next message, and sends it to the members after the commit. */
    private long note(UUID id, String by, Type type, String text, String about, Instant now) {
        long seq = store.nextSeq(id, now);
        ChatMessage note = ChatMessage.of(Ids.uuidV7(), id, seq, by, null, type, text, about, now);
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
        return store.member(conversationId(id), account, tenant()).filter(MemberRow::active)
            .orElseThrow(() -> notFound(id));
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
        private Duration editWindow = Duration.ofMinutes(15);
        private Storage storage;
        private long maxAttachmentSize = 25L << 20;
        private List<String> attachmentTypes = List.of("image/*", "video/*", "audio/*", "application/pdf", "text/plain");
        private int rate = 60;
        private Duration retention;
        private Duration purgeEvery = Duration.ofHours(1);
        private final List<MessageFilter> filters = new ArrayList<>();
        private AppEvents events;
        private String tenantClaim;
        private boolean encrypt;
        private ChatPush push;
        private Duration pushDelay = Duration.ofSeconds(3);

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

        /** How long after sending a sender can edit a message, or delete it for everyone: 15 minutes by default. */
        public Builder editWindow(Duration editWindow) {
            if (editWindow.isNegative()) {
                throw new IllegalArgumentException("marlin.chat.edit-window is " + editWindow + ". Use 0s to turn edits"
                    + " off, or a time such as 15m.");
            }
            this.editWindow = editWindow;
            return this;
        }

        /** Where files sent in messages are kept, such as the storage StorageModule provides. */
        public Builder storage(Storage storage) {
            this.storage = Objects.requireNonNull(storage);
            return this;
        }

        /** The largest file a message can carry: 25 MB by default. */
        public Builder maxAttachmentSize(long bytes) {
            if (bytes < 1) {
                throw new IllegalArgumentException("marlin.chat.attachments.max-size is " + bytes + ". Use a size such as"
                    + " 25MB.");
            }
            this.maxAttachmentSize = bytes;
            return this;
        }

        /**
         * The types of file messages can carry, such as {@code image/*} or {@code application/pdf}:
         * images, video, audio, PDFs and plain text by default.
         */
        public Builder attachmentTypes(List<String> types) {
            if (types.isEmpty()) {
                throw new IllegalArgumentException("marlin.chat.attachments.types is empty. List the types messages can"
                    + " carry, such as image/*, application/pdf.");
            }
            this.attachmentTypes = types.stream().map(t -> t.strip().toLowerCase(java.util.Locale.ROOT)).toList();
            return this;
        }

        /** The most messages an account may send a minute: 60 by default; 0 for no limit. */
        public Builder rate(int perMinute) {
            if (perMinute < 0) {
                throw new IllegalArgumentException("marlin.chat.rate is " + perMinute + ". Use 0 for no limit, or a"
                    + " number of messages a minute such as 60.");
            }
            this.rate = perMinute;
            return this;
        }

        /** How long messages are kept, such as 365d; null, the default, keeps them all. */
        public Builder retention(Duration retention) {
            if (retention != null && (retention.isNegative() || retention.isZero())) {
                throw new IllegalArgumentException("marlin.chat.retention is " + retention + ". Use a time such as"
                    + " 365d, or leave it out to keep messages.");
            }
            this.retention = retention;
            return this;
        }

        /** How often old messages and unsent files are deleted: hourly by default; 0s to only purge on call. */
        public Builder purgeEvery(Duration every) {
            if (every.isNegative()) {
                throw new IllegalArgumentException("marlin.chat.purge-every is " + every + ". Use a time such as 1h, or"
                    + " 0s to purge only when the app calls chat.purge().");
            }
            this.purgeEvery = every;
            return this;
        }

        /** Checks each message before it's stored or edited, in the order added: to mask words, or refuse. */
        public Builder filter(MessageFilter filter) {
            this.filters.add(Objects.requireNonNull(filter));
            return this;
        }

        /** The app's events, to get a {@link ChatEvent} for each step. */
        public Builder events(AppEvents events) {
            this.events = Objects.requireNonNull(events);
            return this;
        }

        /**
         * The caller's claim that names its tenant, such as {@code tenant}: each tenant then sees only
         * its own conversations. Off by default.
         */
        public Builder tenantClaim(String claim) {
            this.tenantClaim = claim == null || claim.isBlank() ? null : claim.strip();
            return this;
        }

        /**
         * Keeps the text of messages encrypted in the database, with the keys of the Db's encryption.
         * Search is off then, since the database can't read the text.
         */
        public Builder encrypt(boolean encrypt) {
            this.encrypt = encrypt;
            return this;
        }

        /**
         * Tells members who aren't connected about new messages, such as {@code chat/ChatNotices},
         * which `marlin add notifications` writes. Off by default.
         */
        public Builder push(ChatPush push) {
            this.push = Objects.requireNonNull(push);
            return this;
        }

        /** How long a push for a new message waits, so reading it elsewhere first withdraws it: 3s by default. */
        public Builder pushDelay(Duration delay) {
            if (delay == null || delay.isNegative() || delay.compareTo(Duration.ofMinutes(10)) > 0) {
                throw new IllegalArgumentException("marlin.chat.push-delay is " + delay + ". Use 0s to 10m, such as 3s.");
            }
            this.pushDelay = delay;
            return this;
        }

        /** The clock messages are stamped with; for tests. */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /**
         * Reads {@code marlin.chat.max-length}, {@code max-members}, {@code sync-page}, {@code
         * edit-window}, {@code attachments.max-size}, {@code attachments.types}, {@code rate},
         * {@code retention}, {@code purge-every}, {@code tenant-claim}, {@code encrypt} and
         * {@code push-delay}.
         */
        public Builder fromConfig(Config config) {
            maxLength(config.getInt("marlin.chat.max-length", maxLength));
            maxMembers(config.getInt("marlin.chat.max-members", maxMembers));
            syncPage(config.getInt("marlin.chat.sync-page", syncPage));
            editWindow(config.getDuration("marlin.chat.edit-window", editWindow));
            maxAttachmentSize(config.getSize("marlin.chat.attachments.max-size", maxAttachmentSize));
            List<String> types = config.getList("marlin.chat.attachments.types");
            if (!types.isEmpty()) {
                attachmentTypes(types);
            }
            rate(config.getInt("marlin.chat.rate", rate));
            retention(config.getDuration("marlin.chat.retention", retention));
            purgeEvery(config.getDuration("marlin.chat.purge-every", purgeEvery));
            tenantClaim(config.getString("marlin.chat.tenant-claim", tenantClaim));
            encrypt(config.getBoolean("marlin.chat.encrypt", encrypt));
            pushDelay(config.getDuration("marlin.chat.push-delay", pushDelay));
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
