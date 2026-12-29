package dev.blackmarlin.chat;

import dev.blackmarlin.chat.ChatMessage.Type;
import dev.blackmarlin.chat.ChatStore.AttachmentRow;
import dev.blackmarlin.chat.ChatStore.MemberRow;
import dev.blackmarlin.chat.ChatStore.MemberView;
import dev.blackmarlin.chat.Conversation.Kind;
import dev.blackmarlin.chat.Conversation.Role;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Upload;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Ids;
import dev.blackmarlin.sockets.SocketSession;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.storage.PresignedUpload;
import dev.blackmarlin.storage.Storage;
import dev.blackmarlin.storage.StorageException;
import dev.blackmarlin.storage.StoredObject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
 * {@code message.edited}, {@code message.deleted} and {@code message.reaction} to members,
 * {@code message.hidden} to an account's own connections, {@code conversation.new},
 * {@code conversation.read}, {@code conversation.left} and {@code chat.typing}.
 */
public final class Chat {

    /** The presence room of a conversation: {@code chat:<id>}. */
    public static final String ROOM = "chat:";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.chat");
    private static final int HISTORY_PAGE = 50;
    private static final int HISTORY_MAX = 100;
    private static final int ROOMS_ON_OPEN = 500;
    private static final long TYPING_EVERY_MS = 3_000;
    private static final int MAX_ATTACHMENTS = 10;
    private static final int MAX_EMOJIS = 20;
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
    private final Map<String, Long> typedAt = new ConcurrentHashMap<>();

    private Chat(Builder builder) {
        this.db = builder.db;
        this.store = new ChatStore(builder.db);
        this.sockets = builder.sockets;
        this.clock = builder.clock;
        this.maxLength = builder.maxLength;
        this.maxMembers = builder.maxMembers;
        this.syncPage = builder.syncPage;
        this.editWindow = builder.editWindow;
        this.storage = builder.storage;
        this.maxAttachmentSize = builder.maxAttachmentSize;
        this.attachmentTypes = builder.attachmentTypes;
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
        db.inTransaction(tx -> {
            Instant now = clock.instant();
            store.insertConversation(id, Kind.GROUP, title, null, owner, now);
            long seq = store.nextSeq(id, now);
            store.insert(ChatMessage.of(Ids.uuidV7(), id, seq, owner, null, Type.CREATED, title, null, now));
            for (String member : members) {
                store.join(id, member, member.equals(owner) ? Role.OWNER : Role.MEMBER, seq, now);
            }
            store.moveTo(id, owner, seq, seq);
            db.afterCommit(() -> conversationNew(id, List.copyOf(members)));
            return null;
        });
        return summary(owner, id);
    }

    /** The conversations the account is in, latest activity first. */
    public List<Conversation> conversations(String account) {
        return withFiles(store.summaries(account));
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

    /**
     * Sends text, files or both over HTTP, maybe as a reply and with mentions. A retry with the same
     * {@code clientId} returns the stored message.
     */
    public ChatMessage send(String account, UUID conversationId, NewMessage message) {
        return send(account, conversationId, message.clientId(), message.text(), message.replyTo(), message.mentions(),
            message.attachments(), null);
    }

    /**
     * Sends text from the chat socket. The connection gets {@code message.sent} once it's stored,
     * and every member's other connections {@code message.new}. A retry with the same {@code
     * clientId} gets {@code message.sent} again, and nobody gets the message twice.
     */
    public ChatMessage send(SocketSession session, SendMessage message) {
        return send(session.user().subject(), message.conversationId(), message.clientId(), message.text(),
            message.replyTo(), message.mentions(), message.attachments(), session);
    }

    private ChatMessage send(String account, UUID conversationId, String clientId, String text, UUID replyTo,
                             List<String> mentions, List<UUID> attachments, SocketSession session) {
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
        if (hasText) {
            checkLength(text);
        }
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
            Quote quote = replyTo == null ? null : quote(id, me, replyTo);
            List<String> named = mentions(id, account, mentions);
            List<Attachment> sent = new ArrayList<>();
            for (UUID file : files) {
                AttachmentRow row = sendable(id, account, file);
                long size = row.uploaded() ? row.attachment().size() : uploadedSize(row);
                sent.add(new Attachment(file, id, row.attachment().name(), row.attachment().contentType(), size));
            }
            Instant now = clock.instant();
            long seq = store.nextSeq(id, now);
            ChatMessage stored = new ChatMessage(Ids.uuidV7(), id, seq, account, client, Type.TEXT, hasText ? text : null,
                null, quote, named, List.copyOf(sent), List.of(), now, null, null);
            store.insert(stored);
            for (Attachment file : sent) {
                store.attach(file.id(), stored.id(), file.size());
            }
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
        return withExtras(account, store.history(account, id, me.visibleFrom(),
            before == null ? me.lastSeq() + 1 : before, size));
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
        checkLength(text);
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
            if (text.equals(message.text()) && named.equals(message.mentions())) {
                return null;
            }
            store.keepVersion(messageId, message.text(), now);
            store.edit(messageId, text, named, now);
            MessageEdited edited = new MessageEdited(id, messageId, message.seq(), text, named, now);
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
            store.keepVersion(messageId, message.text(), now);
            store.delete(messageId, now);
            List<String> files = store.detach(messageId);
            MessageDeleted deleted = new MessageDeleted(id, messageId, message.seq(), account, now);
            db.afterCommit(() -> {
                sockets.users(store.accounts(id)).send("message.deleted", deleted);
                files.forEach(this::deleteFile);
            });
            return null;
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
            return new ChatSync(withFiles(store.summaries(account)), List.of(), List.of(),
                new Cursor(horizon, null, null).encode(), false);
        }
        Cursor from = Cursor.decode(cursor);
        String horizon;
        List<Conversation> conversations;
        List<UUID> hidden;
        if (from.after() == null) {
            // Taken before reading, so the next sync starts where this one can't have missed anything.
            horizon = store.horizon();
            conversations = withFiles(store.changedSummaries(account, from.since()));
            hidden = store.hiddenSince(account, from.since());
        } else {
            horizon = from.horizon();
            conversations = List.of();
            hidden = List.of();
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
        return new ChatSync(conversations, withExtras(account, page.stream().map(ChatStore.Changed::message).toList()),
            hidden, next.encode(), more);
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
        return messages.stream().map(m -> m.withExtras(files.getOrDefault(m.id(), List.of()),
            reactions.getOrDefault(m.id(), List.of()))).toList();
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
        private Duration editWindow = Duration.ofMinutes(15);
        private Storage storage;
        private long maxAttachmentSize = 25L << 20;
        private List<String> attachmentTypes = List.of("image/*", "video/*", "audio/*", "application/pdf", "text/plain");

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

        /** The clock messages are stamped with; for tests. */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /**
         * Reads {@code marlin.chat.max-length}, {@code max-members}, {@code sync-page}, {@code
         * edit-window}, {@code attachments.max-size} and {@code attachments.types}.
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
