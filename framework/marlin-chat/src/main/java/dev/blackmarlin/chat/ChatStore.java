package dev.blackmarlin.chat;

import dev.blackmarlin.chat.ChatMessage.Type;
import dev.blackmarlin.chat.Conversation.Kind;
import dev.blackmarlin.chat.Conversation.Role;
import dev.blackmarlin.data.Columns;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The SQL behind {@link Chat}, on the tables in {@code marlin_chat.sql}. Postgres only.
 *
 * <p>Methods that find conversations by account take the tenant: null sees every tenant's (an
 * app without tenants, or work across tenants), a tenant sees only its own.
 */
final class ChatStore {

    /** A member's row, with the conversation's last seq. */
    record MemberRow(UUID conversationId, Kind kind, String account, Role role, long visibleFrom, Instant leftAt,
                     long deliveredUpTo, long readUpTo, long lastSeq, Instant joinedAt) {

        boolean active() {
            return leftAt == null;
        }
    }

    /** A member with their settings and last seen, for the members list and receipts. */
    record MemberView(String account, Role role, Instant joinedAt, long visibleFrom, long deliveredUpTo, long readUpTo,
                      boolean showsReads, Instant lastSeen) {
    }

    /** Where encrypted text is written, so it only decrypts there. */
    private static final String SEALED = "chat_messages.text";
    private static final String SEALED_VERSION = "chat_message_versions.text";

    private static final String MESSAGE = "m.id, m.conversation_id, m.seq, m.sender, m.client_id, m.type, m.text,"
        + " m.text_sealed, m.about, m.reply_to, m.thread_root, m.reply_count, m.last_reply_at, m.mentions, m.created_at,"
        + " m.edited_at, m.deleted_at, q.seq as q_seq, q.sender as q_sender, q.text as q_text,"
        + " q.text_sealed as q_text_sealed, q.deleted_at as q_deleted";

    // Messages with the one each replies to, for its quote.
    private static final String MESSAGES = " from chat_messages m left join chat_messages q on q.id = m.reply_to";

    // Leaves out messages the reader deleted for itself; takes the reader's account.
    private static final String NOT_HIDDEN = " and not exists (select 1 from chat_hidden h where h.message_id = m.id"
        + " and h.account = ?)";

    // Only the tenant's conversations, or every one for a null tenant; takes the tenant twice.
    private static final String TENANT = " and (cast(? as varchar) is null or c.tenant = ?)";

    // A conversation as one member (me) sees it. The two mins say how far the other members are;
    // members who hide their reads don't count towards others_read.
    private static final String SUMMARY = "select c.id, c.kind, c.title, c.created_at, c.last_seq, c.last_message_at,"
        + " me.role, me.visible_from, me.left_at, me.delivered_up_to, me.read_up_to,"
        + " coalesce(mine.show_read_receipts, true) as i_show_reads,"
        + " (select count(*) from chat_members x where x.conversation_id = c.id and x.left_at is null) as member_count,"
        + " (select min(x.account) from chat_members x where c.kind = 'DIRECT' and x.conversation_id = c.id"
        + "   and x.account <> me.account) as other,"
        + " (select min(x.delivered_up_to) from chat_members x where x.conversation_id = c.id and x.account <> me.account"
        + "   and x.left_at is null) as others_delivered,"
        + " (select min(x.read_up_to) from chat_members x left join chat_accounts a on a.account = x.account"
        + "   where x.conversation_id = c.id and x.account <> me.account and x.left_at is null"
        + "   and coalesce(a.show_read_receipts, true)) as others_read,"
        + " (select count(*) from chat_messages x where x.conversation_id = c.id and x.seq > me.read_up_to"
        + "   and x.deleted_at is null and x.mentions @> array[me.account::text]) as mention_count,"
        + " (select count(*) from chat_messages x where x.conversation_id = c.id and x.seq > me.read_up_to"
        + "   and x.thread_root is null) as unread_count,"
        + " lm.id as lm_id, lm.seq as lm_seq, lm.sender as lm_sender, lm.client_id as lm_client_id, lm.type as lm_type,"
        + " lm.text as lm_text, lm.text_sealed as lm_text_sealed, lm.about as lm_about, lm.created_at as lm_created_at,"
        + " lm.edited_at as lm_edited_at, lm.deleted_at as lm_deleted_at, lm.thread_root as lm_thread"
        + " from chat_members me"
        + " join chat_conversations c on c.id = me.conversation_id"
        + " left join chat_accounts mine on mine.account = me.account"
        + " left join lateral (select * from chat_messages x where x.conversation_id = c.id and x.thread_root is null"
        + "   and x.seq >= me.visible_from and me.left_at is null order by x.seq desc fetch first 1 rows only) lm on true";

    private final Db db;
    private final boolean encrypt;

    ChatStore(Db db, boolean encrypt) {
        this.db = db;
        this.encrypt = encrypt;
    }

    // Conversations

    Optional<UUID> direct(String key) {
        return db.queryOne("select id from chat_conversations where direct_key = ?", row -> row.getObject("id", UUID.class),
            key);
    }

    void insertConversation(UUID id, Kind kind, String title, String createdBy, String tenant, Instant at) {
        db.update("insert into chat_conversations (id, kind, title, created_by, tenant, created_at) values (?, ?, ?, ?, ?, ?)",
            id, kind.name(), Sql.typed(title, "varchar"), createdBy, Sql.typed(tenant, "varchar"), at);
    }

    /** Inserts a direct conversation unless the pair has one; true when this call made it. */
    boolean insertDirect(UUID id, String directKey, String createdBy, String tenant, Instant at) {
        return db.update("insert into chat_conversations (id, kind, direct_key, created_by, tenant, created_at)"
                + " values (?, 'DIRECT', ?, ?, ?, ?) on conflict (direct_key) do nothing",
            id, directKey, createdBy, Sql.typed(tenant, "varchar"), at) == 1;
    }

    /**
     * Locks the conversation's row until the transaction ends, so its seq and its members change
     * one writer at a time, and returns its last seq.
     */
    long lock(UUID conversationId) {
        return db.queryOne("select last_seq from chat_conversations where id = ? for update",
            row -> row.getLong("last_seq"), conversationId).orElse(-1L);
    }

    /** The next seq, under the row lock {@link #lock} took. */
    long nextSeq(UUID conversationId, Instant at) {
        return db.queryOne("update chat_conversations set last_seq = last_seq + 1, last_message_at = ?,"
                + " changed_in = pg_current_xact_id() where id = ? returning last_seq",
            row -> row.getLong("last_seq"), at, conversationId).orElseThrow();
    }

    void rename(UUID conversationId, String title) {
        db.update("update chat_conversations set title = ?, changed_in = pg_current_xact_id() where id = ?", title,
            conversationId);
    }

    Optional<Conversation> summary(String account, UUID conversationId) {
        return db.queryOne(SUMMARY + " where me.account = ? and c.id = ?", ChatStore::summary, account, conversationId);
    }

    /** The conversations the account is in now, latest activity first. */
    List<Conversation> summaries(String account, String tenant) {
        return db.query(SUMMARY + " where me.account = ? and me.left_at is null" + TENANT
                + " order by coalesce(c.last_message_at, c.created_at) desc, c.id", ChatStore::summary, account,
            Sql.typed(tenant, "varchar"), Sql.typed(tenant, "varchar"));
    }

    /** The account's conversations, left ones too, where anything changed in transaction {@code since} or later. */
    List<Conversation> changedSummaries(String account, String since, String tenant) {
        return db.query(SUMMARY + " where me.account = ? and (c.changed_in >= ?::xid8 or exists (select 1 from"
                + " chat_members x where x.conversation_id = c.id and x.changed_in >= ?::xid8))" + TENANT
                + " order by coalesce(c.last_message_at, c.created_at) desc, c.id",
            ChatStore::summary, account, since, since, Sql.typed(tenant, "varchar"), Sql.typed(tenant, "varchar"));
    }

    // Members

    /** The account's membership of a conversation of the tenant. */
    Optional<MemberRow> member(UUID conversationId, String account, String tenant) {
        return db.queryOne("select me.conversation_id, c.kind, me.account, me.role, me.visible_from, me.left_at,"
                + " me.delivered_up_to, me.read_up_to, c.last_seq, me.joined_at from chat_members me"
                + " join chat_conversations c on c.id = me.conversation_id where me.conversation_id = ? and me.account = ?"
                + TENANT,
            ChatStore::member, conversationId, account, Sql.typed(tenant, "varchar"), Sql.typed(tenant, "varchar"));
    }

    /** Locks a member's row until the transaction ends, so two devices moving its numbers take turns. */
    void lockMember(UUID conversationId, String account) {
        db.query("select 1 from chat_members where conversation_id = ? and account = ? for update", row -> 1,
            conversationId, account);
    }

    /** Adds the account, or brings back one who left, seeing messages from {@code visibleFrom}. */
    void join(UUID conversationId, String account, Role role, long visibleFrom, Instant at) {
        db.update("insert into chat_members (conversation_id, account, role, joined_at, visible_from, delivered_up_to,"
                + " read_up_to) values (?, ?, ?, ?, ?, ?, ?) on conflict (conversation_id, account) do update set"
                + " role = excluded.role, joined_at = excluded.joined_at, visible_from = excluded.visible_from,"
                + " delivered_up_to = excluded.delivered_up_to, read_up_to = excluded.read_up_to, left_at = null,"
                + " changed_in = pg_current_xact_id()",
            conversationId, account, role.name(), at, visibleFrom, visibleFrom - 1, visibleFrom - 1);
    }

    void leave(UUID conversationId, String account, Instant at) {
        db.update("update chat_members set left_at = ?, changed_in = pg_current_xact_id()"
            + " where conversation_id = ? and account = ?", at, conversationId, account);
    }

    void role(UUID conversationId, String account, Role role) {
        db.update("update chat_members set role = ?, changed_in = pg_current_xact_id()"
            + " where conversation_id = ? and account = ?", role.name(), conversationId, account);
    }

    /** The member who takes over a group whose owner leaves: the earliest admin, else the earliest member. */
    Optional<String> successor(UUID conversationId, String leaving) {
        return db.queryOne("select account from chat_members where conversation_id = ? and account <> ? and left_at is null"
                + " order by case role when 'ADMIN' then 0 else 1 end, joined_at, account fetch first 1 rows only",
            row -> row.getString("account"), conversationId, leaving);
    }

    /** The conversations the account is in now, latest activity first, up to {@code limit}. */
    List<UUID> ids(String account, int limit, String tenant) {
        return db.query("select c.id from chat_members me join chat_conversations c on c.id = me.conversation_id"
                + " where me.account = ? and me.left_at is null" + TENANT
                + " order by coalesce(c.last_message_at, c.created_at) desc fetch first " + limit + " rows only",
            row -> row.getObject("id", UUID.class), account, Sql.typed(tenant, "varchar"), Sql.typed(tenant, "varchar"));
    }

    /** Every conversation the account is in now, in any tenant, with its kind. */
    List<MemberRow> memberships(String account) {
        return db.query("select me.conversation_id, c.kind, me.account, me.role, me.visible_from, me.left_at,"
                + " me.delivered_up_to, me.read_up_to, c.last_seq, me.joined_at from chat_members me"
                + " join chat_conversations c on c.id = me.conversation_id where me.account = ? and me.left_at is null",
            ChatStore::member, account);
    }

    /** The members now, in the order they joined. */
    List<String> accounts(UUID conversationId) {
        return db.query("select account from chat_members where conversation_id = ? and left_at is null"
            + " order by joined_at, account", row -> row.getString("account"), conversationId);
    }

    List<MemberView> members(UUID conversationId) {
        return db.query("select m.account, m.role, m.joined_at, m.visible_from, m.delivered_up_to, m.read_up_to,"
                + " coalesce(a.show_read_receipts, true) as shows, a.last_seen_at from chat_members m"
                + " left join chat_accounts a on a.account = m.account"
                + " where m.conversation_id = ? and m.left_at is null order by m.joined_at, m.account",
            row -> new MemberView(row.getString("account"), Role.valueOf(row.getString("role")), at(row, "joined_at"),
                row.getLong("visible_from"), row.getLong("delivered_up_to"), row.getLong("read_up_to"), row.getBoolean("shows"),
                at(row, "last_seen_at")), conversationId);
    }

    /** Moves a member's numbers forward, never back; reading a message also delivers it. */
    void moveTo(UUID conversationId, String account, long delivered, long read) {
        db.update("update chat_members set delivered_up_to = greatest(delivered_up_to, ?),"
                + " read_up_to = greatest(read_up_to, ?), changed_in = pg_current_xact_id()"
                + " where conversation_id = ? and account = ? and (delivered_up_to < ? or read_up_to < ?)",
            delivered, read, conversationId, account, delivered, read);
    }

    /**
     * How far every active member but {@code skip} and {@code mover} has got, for the {@code
     * column} given; empty when there's nobody else. With {@code readsOnly}, members who hide
     * their reads don't count.
     */
    Optional<Long> othersUpTo(UUID conversationId, String column, String skip, String mover, boolean readsOnly) {
        // min() over no rows is one row holding null, which a row mapper can't return.
        return db.query("select min(m." + column + ") as up_to from chat_members m"
                + " left join chat_accounts a on a.account = m.account where m.conversation_id = ? and m.left_at is null"
                + " and m.account <> ? and m.account <> ?" + (readsOnly ? " and coalesce(a.show_read_receipts, true)" : ""),
            row -> {
                long value = row.getLong("up_to");
                return row.wasNull() ? Optional.<Long>empty() : Optional.of(value);
            }, conversationId, skip, mover).getFirst();
    }

    /** Messages in the main conversation after seq {@code after}, for the unread count. */
    long unread(UUID conversationId, long after) {
        return db.queryOne("select count(*) as n from chat_messages where conversation_id = ? and seq > ?"
            + " and thread_root is null", row -> row.getLong("n"), conversationId, after).orElse(0L);
    }

    /** Who sent text in {@code (after, upTo]}, other than {@code account}. */
    List<String> senders(UUID conversationId, long after, long upTo, String account) {
        return db.query("select distinct sender from chat_messages where conversation_id = ? and seq > ? and seq <= ?"
            + " and sender <> ? and type = 'TEXT'", row -> row.getString("sender"), conversationId, after, upTo, account);
    }

    // Messages

    Optional<ChatMessage> byClientId(UUID conversationId, String sender, String clientId) {
        return db.queryOne("select " + MESSAGE + MESSAGES + " where m.conversation_id = ? and m.sender = ?"
            + " and m.client_id = ?", ChatStore::message, conversationId, sender, clientId);
    }

    Optional<ChatMessage> message(UUID conversationId, UUID id) {
        return db.queryOne("select " + MESSAGE + MESSAGES + " where m.conversation_id = ? and m.id = ?",
            ChatStore::message, conversationId, id);
    }

    void insert(ChatMessage m) {
        db.update("insert into chat_messages (id, conversation_id, seq, sender, client_id, type, text, text_sealed, about,"
                + " reply_to, thread_root, mentions, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            m.id(), m.conversationId(), m.seq(), m.sender(), Sql.typed(m.clientId(), "varchar"), m.type().name(),
            plain(m.text()), sealed(m.text(), SEALED), Sql.typed(m.about(), "varchar"),
            Sql.typed(m.replyTo() == null ? null : m.replyTo().id(), "uuid"), Sql.typed(m.thread(), "uuid"),
            Sql.array("text", m.mentions()), m.createdAt());
    }

    /** Counts a reply on its thread's first message. */
    void replied(UUID root, Instant at) {
        db.update("update chat_messages set reply_count = reply_count + 1, last_reply_at = ?,"
            + " changed_in = pg_current_xact_id() where id = ?", at, root);
    }

    /**
     * Up to {@code limit} messages before {@code before}, from {@code from} on, newest last, without
     * hidden ones: the main conversation, or with {@code thread} that thread's replies.
     */
    List<ChatMessage> history(String reader, UUID conversationId, long from, long before, int limit, UUID thread) {
        String where = thread == null ? " and m.thread_root is null" : " and m.thread_root = ?";
        List<Object> params = new ArrayList<>(List.of(conversationId, from, before));
        if (thread != null) {
            params.add(thread);
        }
        params.add(reader);
        List<ChatMessage> newestFirst = db.query("select " + MESSAGE + MESSAGES + " where m.conversation_id = ?"
                + " and m.seq >= ? and m.seq < ?" + where + NOT_HIDDEN + " order by m.seq desc fetch first " + limit
                + " rows only", ChatStore::message, params.toArray());
        return newestFirst.reversed();
    }

    /**
     * Messages in the account's conversations written in transaction {@code since} or later, by
     * transaction, conversation and seq, after {@code after} when paging.
     */
    List<Changed> changedMessages(String account, String since, Cursor.Position after, int limit, String tenant) {
        String page = after == null ? "" : " and (m.changed_in, m.conversation_id, m.seq) > (?::xid8, ?, ?)";
        String sql = "select " + MESSAGE + ", m.changed_in::text as changed" + MESSAGES
            + " join chat_members me on me.conversation_id = m.conversation_id and me.account = ?"
            + " join chat_conversations c on c.id = m.conversation_id"
            + " where me.left_at is null and m.seq >= me.visible_from and m.changed_in >= ?::xid8" + NOT_HIDDEN + TENANT
            + page + " order by m.changed_in, m.conversation_id, m.seq fetch first " + limit + " rows only";
        List<Object> params = new ArrayList<>(List.of(account, since, account));
        params.add(Sql.typed(tenant, "varchar"));
        params.add(Sql.typed(tenant, "varchar"));
        if (after != null) {
            params.addAll(List.of(after.transaction(), after.conversationId(), after.seq()));
        }
        return db.query(sql, ChatStore::changed, params.toArray());
    }

    /**
     * The oldest transaction still running: every transaction before it has finished, so a sync
     * from here can't miss a write that commits late.
     */
    String horizon() {
        return db.queryOne("select pg_snapshot_xmin(pg_current_snapshot())::text as xmin", row -> row.getString("xmin"))
            .orElseThrow();
    }

    /** The messages the account hid in transaction {@code since} or later. */
    List<UUID> hiddenSince(String account, String since, String tenant) {
        return db.query("select h.message_id from chat_hidden h join chat_conversations c on c.id = h.conversation_id"
                + " where h.account = ? and h.changed_in >= ?::xid8" + TENANT + " order by h.changed_in, h.message_id",
            row -> row.getObject("message_id", UUID.class), account, since, Sql.typed(tenant, "varchar"),
            Sql.typed(tenant, "varchar"));
    }

    /** Hides a message from one account; false when it already was. */
    boolean hide(UUID conversationId, UUID messageId, String account) {
        return db.update("insert into chat_hidden (message_id, account, conversation_id) values (?, ?, ?)"
            + " on conflict (message_id, account) do nothing", messageId, account, conversationId) == 1;
    }

    /** Locks a message's row until the transaction ends. */
    void lockMessage(UUID messageId) {
        db.query("select 1 from chat_messages where id = ? for update", row -> 1, messageId);
    }

    /** Keeps the text a message had before it changes, for moderators. */
    void keepVersion(UUID messageId, String text, Instant at) {
        db.update("insert into chat_message_versions (message_id, version, text, text_sealed, replaced_at) select ?,"
                + " coalesce(max(version), 0) + 1, ?, ?, ? from chat_message_versions where message_id = ?",
            messageId, plain(text), sealed(text, SEALED_VERSION), at, messageId);
    }

    List<MessageVersion> versions(UUID messageId) {
        return db.query("select version, text, text_sealed, replaced_at from chat_message_versions where message_id = ?"
                + " order by version",
            row -> new MessageVersion(row.getInt("version"), text(row, "text", "text_sealed", SEALED_VERSION),
                at(row, "replaced_at")), messageId);
    }

    void edit(UUID messageId, String text, List<String> mentions, Instant at) {
        db.update("update chat_messages set text = ?, text_sealed = ?, mentions = ?, edited_at = ?,"
                + " changed_in = pg_current_xact_id() where id = ?",
            plain(text), sealed(text, SEALED), Sql.array("text", mentions), at, messageId);
    }

    /** Deletes a message for everyone: its text, mentions, reactions, pins and files go, and its seq stays. */
    void delete(UUID messageId, Instant at) {
        db.update("update chat_messages set text = null, text_sealed = null, mentions = '{}', deleted_at = ?,"
            + " changed_in = pg_current_xact_id() where id = ?", at, messageId);
        db.update("delete from chat_reactions where message_id = ?", messageId);
        db.update("delete from chat_pins where message_id = ?", messageId);
    }

    /** Marks a message changed, so a sync returns it again. */
    void touch(UUID messageId) {
        db.update("update chat_messages set changed_in = pg_current_xact_id() where id = ?", messageId);
    }

    /** Messages the account sent since {@code since}, for {@code marlin.chat.rate}. */
    int sentSince(String account, Instant since) {
        return db.queryOne("select count(*) as n from chat_messages where sender = ? and created_at > ? and type = 'TEXT'",
            row -> row.getInt("n"), account, since).orElse(0);
    }

    /**
     * Up to {@code limit} messages matching {@code query}, newest first, in the account's
     * conversations (or one of them), from when it joined, without hidden or deleted ones.
     */
    List<ChatMessage> search(String account, String query, UUID conversationId, int limit, String tenant) {
        List<Object> params = new ArrayList<>(List.of(account, query, account));
        params.add(Sql.typed(tenant, "varchar"));
        params.add(Sql.typed(tenant, "varchar"));
        String one = "";
        if (conversationId != null) {
            one = " and m.conversation_id = ?";
            params.add(conversationId);
        }
        return db.query("select " + MESSAGE + MESSAGES
                + " join chat_members me on me.conversation_id = m.conversation_id and me.account = ?"
                + " join chat_conversations c on c.id = m.conversation_id"
                + " where me.left_at is null and m.seq >= me.visible_from and m.type = 'TEXT' and m.deleted_at is null"
                + " and m.search @@ websearch_to_tsquery('simple', ?)" + NOT_HIDDEN + TENANT + one
                + " order by m.created_at desc, m.id fetch first " + limit + " rows only",
            ChatStore::message, params.toArray());
    }

    // Threads

    /** Moves the account's read number for a thread forward; true when it moved. */
    boolean readThread(UUID conversationId, UUID root, String account, long upTo) {
        return db.update("insert into chat_thread_reads (conversation_id, root, account, read_up_to) values (?, ?, ?, ?)"
                + " on conflict (root, account) do update set read_up_to = greatest(chat_thread_reads.read_up_to,"
                + " excluded.read_up_to) where chat_thread_reads.read_up_to < excluded.read_up_to",
            conversationId, root, account, upTo) == 1;
    }

    /** For each thread, the replies from others after the reader last read it. */
    Map<UUID, Long> threadUnread(List<UUID> roots, String reader) {
        Map<UUID, Long> unread = new HashMap<>();
        db.query("select m.thread_root, count(*) as n from chat_messages m left join chat_thread_reads r"
                + " on r.root = m.thread_root and r.account = ? where m.thread_root = any(?) and m.sender <> ?"
                + " and m.deleted_at is null and m.seq > coalesce(r.read_up_to, 0) group by m.thread_root",
            row -> unread.put(row.getObject("thread_root", UUID.class), row.getLong("n")),
            Sql.typed(reader, "varchar"), Sql.array("uuid", roots), Sql.typed(reader, "varchar"));
        return unread;
    }

    // Reactions

    /** Adds a reaction; false when the account already had that emoji on the message. */
    boolean react(UUID messageId, String account, String emoji, Instant at) {
        return db.update("insert into chat_reactions (message_id, account, emoji, created_at) values (?, ?, ?, ?)"
            + " on conflict (message_id, account, emoji) do nothing", messageId, account, emoji, at) == 1;
    }

    boolean unreact(UUID messageId, String account, String emoji) {
        return db.update("delete from chat_reactions where message_id = ? and account = ? and emoji = ?", messageId,
            account, emoji) == 1;
    }

    int reactions(UUID messageId, String emoji) {
        return db.queryOne("select count(*) as n from chat_reactions where message_id = ? and emoji = ?",
            row -> row.getInt("n"), messageId, emoji).orElse(0);
    }

    int emojis(UUID messageId, String account) {
        return db.queryOne("select count(*) as n from chat_reactions where message_id = ? and account = ?",
            row -> row.getInt("n"), messageId, account).orElse(0);
    }

    /** The reactions on each message, as {@code reader} sees them, in the order each emoji first came. */
    Map<UUID, List<Reaction>> reactionsOf(List<UUID> messageIds, String reader) {
        Map<UUID, List<Reaction>> byMessage = new HashMap<>();
        db.query("select message_id, emoji, count(*) as n, bool_or(account = ?) as mine from chat_reactions"
                + " where message_id = any(?) group by message_id, emoji order by message_id, min(created_at), emoji",
            row -> byMessage.computeIfAbsent(row.getObject("message_id", UUID.class), id -> new ArrayList<>())
                .add(new Reaction(row.getString("emoji"), row.getInt("n"), row.getBoolean("mine"))),
            Sql.typed(reader, "varchar"), Sql.array("uuid", messageIds));
        return byMessage;
    }

    // Pins

    boolean pin(UUID conversationId, UUID messageId, String account, Instant at) {
        return db.update("insert into chat_pins (conversation_id, message_id, pinned_by, pinned_at) values (?, ?, ?, ?)"
            + " on conflict (conversation_id, message_id) do nothing", conversationId, messageId, account, at) == 1;
    }

    boolean unpin(UUID conversationId, UUID messageId) {
        return db.update("delete from chat_pins where conversation_id = ? and message_id = ?", conversationId,
            messageId) == 1;
    }

    int pinCount(UUID conversationId) {
        return db.queryOne("select count(*) as n from chat_pins where conversation_id = ?", row -> row.getInt("n"),
            conversationId).orElse(0);
    }

    /** A conversation's pins, latest first: message id, who pinned it and when. */
    record PinRow(UUID messageId, String pinnedBy, Instant pinnedAt) {
    }

    List<PinRow> pins(UUID conversationId) {
        return db.query("select message_id, pinned_by, pinned_at from chat_pins where conversation_id = ?"
                + " order by pinned_at desc, message_id",
            row -> new PinRow(row.getObject("message_id", UUID.class), row.getString("pinned_by"), at(row, "pinned_at")),
            conversationId);
    }

    Set<UUID> pinnedOf(List<UUID> messageIds) {
        return new HashSet<>(db.query("select message_id from chat_pins where message_id = any(?)",
            row -> row.getObject("message_id", UUID.class), Sql.array("uuid", messageIds)));
    }

    // Attachments

    void insertAttachment(Attachment a, String uploader, String key, boolean uploaded, Instant at) {
        db.update("insert into chat_attachments (id, conversation_id, uploader, name, content_type, size, storage_key,"
                + " uploaded, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            a.id(), a.conversationId(), uploader, a.name(), a.contentType(), a.size(), key, uploaded, at);
    }

    /** An attachment with its uploader, message, storage key and whether it's uploaded. */
    record AttachmentRow(Attachment attachment, String uploader, UUID messageId, String key, boolean uploaded) {
    }

    Optional<AttachmentRow> attachment(UUID conversationId, UUID id) {
        return db.queryOne("select id, conversation_id, uploader, message_id, name, content_type, size, storage_key, uploaded"
            + " from chat_attachments where conversation_id = ? and id = ?", ChatStore::attachmentRow, conversationId, id);
    }

    /** Attaches uploaded files to a message, now that their sizes are known. */
    void attach(UUID id, UUID messageId, long size) {
        db.update("update chat_attachments set message_id = ?, size = ?, uploaded = true where id = ?", messageId, size, id);
    }

    /** The files of each message, in the order they were uploaded. */
    Map<UUID, List<Attachment>> attachmentsOf(List<UUID> messageIds) {
        Map<UUID, List<Attachment>> byMessage = new HashMap<>();
        db.query("select id, conversation_id, uploader, message_id, name, content_type, size, storage_key, uploaded"
                + " from chat_attachments where message_id = any(?) order by created_at, id",
            row -> {
                AttachmentRow a = attachmentRow(row);
                return byMessage.computeIfAbsent(a.messageId(), id -> new ArrayList<>()).add(a.attachment());
            },
            Sql.array("uuid", messageIds));
        return byMessage;
    }

    /** Removes a message's files from the table, returning their storage keys to delete after the commit. */
    List<String> detach(UUID messageId) {
        return db.query("delete from chat_attachments where message_id = ? returning storage_key",
            row -> row.getString("storage_key"), messageId);
    }

    // Blocks

    boolean block(String account, String blocked, Instant at) {
        return db.update("insert into chat_blocks (account, blocked, created_at) values (?, ?, ?)"
            + " on conflict (account, blocked) do nothing", account, blocked, at) == 1;
    }

    boolean unblock(String account, String blocked) {
        return db.update("delete from chat_blocks where account = ? and blocked = ?", account, blocked) == 1;
    }

    boolean blocks(String account, String blocked) {
        return db.queryOne("select 1 as yes from chat_blocks where account = ? and blocked = ?", row -> true, account,
            blocked).orElse(false);
    }

    List<Block> blocked(String account) {
        return db.query("select blocked, created_at from chat_blocks where account = ? order by created_at desc, blocked",
            row -> new Block(row.getString("blocked"), at(row, "created_at")), account);
    }

    // Reports

    /** Reports a message; false when the reporter already had. */
    boolean report(Report r) {
        return db.update("insert into chat_reports (id, conversation_id, message_id, reporter, reason, sender, text,"
                + " created_at) values (?, ?, ?, ?, ?, ?, ?, ?) on conflict (message_id, reporter) do nothing",
            r.id(), r.conversationId(), r.messageId(), r.reporter(), Sql.typed(r.reason(), "varchar"), r.sender(),
            Sql.typed(r.text(), "text"), r.createdAt()) == 1;
    }

    private static final String REPORT = "select r.id, r.conversation_id, r.message_id, r.reporter, r.reason, r.sender,"
        + " r.text, r.created_at, r.resolved_at, r.resolved_by, r.resolution from chat_reports r"
        + " join chat_conversations c on c.id = r.conversation_id";

    Optional<Report> report(UUID messageId, String reporter) {
        return db.queryOne(REPORT + " where r.message_id = ? and r.reporter = ?", ChatStore::reportRow, messageId, reporter);
    }

    Optional<Report> reportById(UUID id, String tenant) {
        return db.queryOne(REPORT + " where r.id = ?" + TENANT, ChatStore::reportRow, id, Sql.typed(tenant, "varchar"),
            Sql.typed(tenant, "varchar"));
    }

    /** Reports, oldest first: open ones, or every one. */
    List<Report> reports(boolean openOnly, int limit, String tenant) {
        return db.query(REPORT + " where (not ? or r.resolved_at is null)" + TENANT
                + " order by r.created_at, r.id fetch first " + limit + " rows only",
            ChatStore::reportRow, openOnly, Sql.typed(tenant, "varchar"), Sql.typed(tenant, "varchar"));
    }

    /**
     * A page of reports after the one at ({@code afterAt}, {@code afterId}): open ones oldest first,
     * resolved ones or every one newest first. {@code open} is true, false, or null for every one.
     */
    List<Report> reportPage(Boolean open, Instant afterAt, UUID afterId, int limit, String tenant) {
        boolean oldestFirst = Boolean.TRUE.equals(open);
        String status = open == null ? "" : open ? " and r.resolved_at is null" : " and r.resolved_at is not null";
        String after = afterAt == null ? "" : oldestFirst ? " and (r.created_at, r.id) > (?, ?)" : " and (r.created_at, r.id) < (?, ?)";
        String order = oldestFirst ? " order by r.created_at, r.id" : " order by r.created_at desc, r.id desc";
        List<Object> params = new ArrayList<>();
        if (afterAt != null) {
            params.add(afterAt);
            params.add(afterId);
        }
        params.add(Sql.typed(tenant, "varchar"));
        params.add(Sql.typed(tenant, "varchar"));
        return db.query(REPORT + " where true" + status + after + TENANT + order + " fetch first " + limit + " rows only",
            ChatStore::reportRow, params.toArray());
    }

    void resolve(UUID id, String moderator, String resolution, Instant at) {
        db.update("update chat_reports set resolved_at = ?, resolved_by = ?, resolution = ? where id = ?", at, moderator,
            resolution, id);
    }

    // Keeping

    /** True when no other instance is purging now; held until the transaction ends. */
    boolean purgeLock() {
        return db.queryOne("select pg_try_advisory_xact_lock(7099099) as locked", row -> row.getBoolean("locked"))
            .orElse(false);
    }

    /** Deletes up to {@code limit} messages written before {@code before}, returning their files' keys. */
    List<String> purgeMessages(Instant before, int limit, int[] deleted) {
        List<UUID> ids = db.query("select id from chat_messages where created_at < ? order by created_at"
            + " fetch first " + limit + " rows only", row -> row.getObject("id", UUID.class), before);
        deleted[0] = ids.size();
        if (ids.isEmpty()) {
            return List.of();
        }
        List<String> keys = db.query("delete from chat_attachments where message_id = any(?) returning storage_key",
            row -> row.getString("storage_key"), Sql.array("uuid", ids));
        db.update("delete from chat_messages where id = any(?)", Sql.array("uuid", ids));
        return keys;
    }

    /** Deletes files uploaded before {@code before} and never sent, returning their keys. */
    List<String> purgeUnsent(Instant before) {
        return db.query("delete from chat_attachments where message_id is null and created_at < ? returning storage_key",
            row -> row.getString("storage_key"), before);
    }

    /**
     * Removes what an account wrote, for when it's deleted: its messages' text, mentions and earlier
     * versions (the messages stay as placeholders), its reactions, hidden messages, thread reads,
     * blocks and settings. Returns the keys of the files it uploaded.
     */
    List<String> forget(String account, Instant at) {
        db.update("delete from chat_message_versions v using chat_messages m where m.id = v.message_id and m.sender = ?",
            account);
        db.update("update chat_messages set text = null, text_sealed = null, mentions = '{}',"
            + " deleted_at = coalesce(deleted_at, ?), changed_in = pg_current_xact_id() where sender = ? and type = 'TEXT'",
            at, account);
        db.update("update chat_messages m set changed_in = pg_current_xact_id() from chat_reactions r"
            + " where r.message_id = m.id and r.account = ?", account);
        db.update("delete from chat_reactions where account = ?", account);
        db.update("delete from chat_hidden where account = ?", account);
        db.update("delete from chat_thread_reads where account = ?", account);
        db.update("delete from chat_blocks where account = ? or blocked = ?", account, account);
        db.update("delete from chat_accounts where account = ?", account);
        return db.query("delete from chat_attachments where uploader = ? returning storage_key",
            row -> row.getString("storage_key"), account);
    }

    // Accounts

    boolean showsReads(String account) {
        return db.queryOne("select show_read_receipts from chat_accounts where account = ?",
            row -> row.getBoolean("show_read_receipts"), account).orElse(true);
    }

    void showReads(String account, boolean show) {
        db.update("insert into chat_accounts (account, show_read_receipts) values (?, ?) on conflict (account)"
            + " do update set show_read_receipts = excluded.show_read_receipts", account, show);
        // Others' view of this account's reads changes in every conversation it's in.
        db.update("update chat_members set changed_in = pg_current_xact_id() where account = ? and left_at is null", account);
    }

    void lastSeen(String account, Instant at) {
        db.update("insert into chat_accounts (account, last_seen_at) values (?, ?) on conflict (account)"
            + " do update set last_seen_at = excluded.last_seen_at", account, at);
    }

    // Values and rows

    /** The text column's value: the text, or null when it's kept encrypted. */
    private Object plain(String text) {
        return Sql.typed(encrypt ? null : text, "text");
    }

    /** The text_sealed column's value: the encrypted text, or null when it's kept plain. */
    private Object sealed(String text, String where) {
        return encrypt && text != null ? Sql.encrypt(text, where) : Sql.typed(null, "bytea");
    }

    /** A message, plus the transaction that wrote it, for paging a sync. */
    record Changed(ChatMessage message, String transaction) {
    }

    private static Changed changed(ResultSet row) throws SQLException {
        return new Changed(message(row), row.getString("changed"));
    }

    private static String text(ResultSet row, String plain, String sealed, String where) throws SQLException {
        String text = row.getString(plain);
        return text != null || row.getObject(sealed) == null ? text : Columns.decryptString(row, sealed, where);
    }

    private static ChatMessage message(ResultSet row) throws SQLException {
        UUID replyTo = row.getObject("reply_to", UUID.class);
        Quote quote = null;
        if (replyTo != null && row.getObject("q_sender") != null) {
            String quoted = text(row, "q_text", "q_text_sealed", SEALED);
            quote = new Quote(replyTo, row.getLong("q_seq"), row.getString("q_sender"),
                quoted == null ? null : quoted.substring(0, Math.min(200, quoted.length())), row.getObject("q_deleted") != null);
        }
        int replies = row.getInt("reply_count");
        ThreadInfo thread = replies == 0 ? null : new ThreadInfo(replies, at(row, "last_reply_at"), 0);
        return new ChatMessage(row.getObject("id", UUID.class), row.getObject("conversation_id", UUID.class),
            row.getLong("seq"), row.getString("sender"), row.getString("client_id"), Type.valueOf(row.getString("type")),
            text(row, "text", "text_sealed", SEALED), row.getString("about"), quote, row.getObject("thread_root", UUID.class),
            thread, false, strings(row.getArray("mentions")), List.of(), List.of(), at(row, "created_at"), at(row, "edited_at"),
            at(row, "deleted_at"));
    }

    private static AttachmentRow attachmentRow(ResultSet row) throws SQLException {
        return new AttachmentRow(new Attachment(row.getObject("id", UUID.class), row.getObject("conversation_id", UUID.class),
            row.getString("name"), row.getString("content_type"), row.getLong("size")), row.getString("uploader"),
            row.getObject("message_id", UUID.class), row.getString("storage_key"), row.getBoolean("uploaded"));
    }

    private static Report reportRow(ResultSet row) throws SQLException {
        return new Report(row.getObject("id", UUID.class), row.getObject("conversation_id", UUID.class),
            row.getObject("message_id", UUID.class), row.getString("reporter"), row.getString("reason"),
            row.getString("sender"), row.getString("text"), at(row, "created_at"), at(row, "resolved_at"),
            row.getString("resolved_by"), row.getString("resolution"));
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object value : (Object[]) array.getArray()) {
            values.add((String) value);
        }
        return List.copyOf(values);
    }

    private static MemberRow member(ResultSet row) throws SQLException {
        return new MemberRow(row.getObject("conversation_id", UUID.class), Kind.valueOf(row.getString("kind")),
            row.getString("account"), Role.valueOf(row.getString("role")), row.getLong("visible_from"),
            at(row, "left_at"), row.getLong("delivered_up_to"), row.getLong("read_up_to"), row.getLong("last_seq"),
            at(row, "joined_at"));
    }

    private static Conversation summary(ResultSet row) throws SQLException {
        UUID id = row.getObject("id", UUID.class);
        boolean left = row.getObject("left_at") != null;
        long lastSeq = row.getLong("last_seq");
        long read = row.getLong("read_up_to");
        ChatMessage last = row.getObject("lm_id") == null ? null
            : new ChatMessage(row.getObject("lm_id", UUID.class), id, row.getLong("lm_seq"), row.getString("lm_sender"),
                row.getString("lm_client_id"), Type.valueOf(row.getString("lm_type")),
                text(row, "lm_text", "lm_text_sealed", SEALED), row.getString("lm_about"), null,
                row.getObject("lm_thread", UUID.class), null, false, List.of(), List.of(), List.of(),
                at(row, "lm_created_at"), at(row, "lm_edited_at"), at(row, "lm_deleted_at"));
        Long othersDelivered = nullableLong(row, "others_delivered");
        Long othersRead = row.getBoolean("i_show_reads") ? nullableLong(row, "others_read") : null;
        return new Conversation(id, Kind.valueOf(row.getString("kind")), row.getString("title"), row.getString("other"),
            row.getInt("member_count"), Role.valueOf(row.getString("role")), lastSeq, last,
            left ? 0 : row.getLong("unread_count"), left ? 0 : row.getLong("mention_count"), row.getLong("delivered_up_to"),
            read, othersDelivered, othersRead, left, at(row, "created_at"), at(row, "last_message_at"));
    }

    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    private static Instant at(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
