package dev.blackmarlin.chat;

import dev.blackmarlin.chat.ChatMessage.Type;
import dev.blackmarlin.chat.Conversation.Kind;
import dev.blackmarlin.chat.Conversation.Role;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The SQL behind {@link Chat}, on the tables in {@code marlin_chat.sql}. Postgres only. */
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

    private static final String MESSAGE = "m.id, m.conversation_id, m.seq, m.sender, m.client_id, m.type, m.text, m.about,"
        + " m.reply_to, m.mentions, m.created_at, m.edited_at, m.deleted_at,"
        + " q.seq as q_seq, q.sender as q_sender, left(q.text, 200) as q_text, q.deleted_at as q_deleted";

    // Messages with the one each replies to, for its quote.
    private static final String MESSAGES = " from chat_messages m left join chat_messages q on q.id = m.reply_to";

    // Leaves out messages the reader deleted for itself; takes the reader's account.
    private static final String NOT_HIDDEN = " and not exists (select 1 from chat_hidden h where h.message_id = m.id"
        + " and h.account = ?)";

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
        + " lm.id as lm_id, lm.seq as lm_seq, lm.sender as lm_sender, lm.client_id as lm_client_id, lm.type as lm_type,"
        + " lm.text as lm_text, lm.about as lm_about, lm.created_at as lm_created_at, lm.edited_at as lm_edited_at,"
        + " lm.deleted_at as lm_deleted_at"
        + " from chat_members me"
        + " join chat_conversations c on c.id = me.conversation_id"
        + " left join chat_accounts mine on mine.account = me.account"
        + " left join chat_messages lm on lm.conversation_id = c.id and lm.seq = c.last_seq and lm.seq >= me.visible_from"
        + "   and me.left_at is null";

    private final Db db;

    ChatStore(Db db) {
        this.db = db;
    }

    Db db() {
        return db;
    }

    // Conversations

    Optional<UUID> direct(String key) {
        return db.queryOne("select id from chat_conversations where direct_key = ?", row -> row.getObject("id", UUID.class),
            key);
    }

    void insertConversation(UUID id, Kind kind, String title, String directKey, String createdBy, Instant at) {
        db.update("insert into chat_conversations (id, kind, title, direct_key, created_by, created_at)"
                + " values (?, ?, ?, ?, ?, ?)",
            id, kind.name(), Sql.typed(title, "varchar"), Sql.typed(directKey, "varchar"), createdBy, at);
    }

    /** Inserts a direct conversation unless the pair has one; true when this call made it. */
    boolean insertDirect(UUID id, String directKey, String createdBy, Instant at) {
        return db.update("insert into chat_conversations (id, kind, direct_key, created_by, created_at)"
                + " values (?, 'DIRECT', ?, ?, ?) on conflict (direct_key) do nothing",
            id, directKey, createdBy, at) == 1;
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
    List<Conversation> summaries(String account) {
        return db.query(SUMMARY + " where me.account = ? and me.left_at is null"
            + " order by coalesce(c.last_message_at, c.created_at) desc, c.id", ChatStore::summary, account);
    }

    /** The account's conversations, left ones too, where anything changed in transaction {@code since} or later. */
    List<Conversation> changedSummaries(String account, String since) {
        return db.query(SUMMARY + " where me.account = ? and (c.changed_in >= ?::xid8 or exists (select 1 from"
                + " chat_members x where x.conversation_id = c.id and x.changed_in >= ?::xid8))"
                + " order by coalesce(c.last_message_at, c.created_at) desc, c.id",
            ChatStore::summary, account, since, since);
    }

    // Members

    Optional<MemberRow> member(UUID conversationId, String account) {
        return db.queryOne("select me.conversation_id, c.kind, me.account, me.role, me.visible_from, me.left_at,"
                + " me.delivered_up_to, me.read_up_to, c.last_seq, me.joined_at from chat_members me"
                + " join chat_conversations c on c.id = me.conversation_id where me.conversation_id = ? and me.account = ?",
            ChatStore::member, conversationId, account);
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
    List<UUID> ids(String account, int limit) {
        return db.query("select c.id from chat_members me join chat_conversations c on c.id = me.conversation_id"
                + " where me.account = ? and me.left_at is null order by coalesce(c.last_message_at, c.created_at) desc"
                + " fetch first " + limit + " rows only", row -> row.getObject("id", UUID.class), account);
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
        db.update("insert into chat_messages (id, conversation_id, seq, sender, client_id, type, text, about, reply_to,"
                + " mentions, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            m.id(), m.conversationId(), m.seq(), m.sender(), Sql.typed(m.clientId(), "varchar"), m.type().name(),
            Sql.typed(m.text(), "text"), Sql.typed(m.about(), "varchar"),
            Sql.typed(m.replyTo() == null ? null : m.replyTo().id(), "uuid"), Sql.array("text", m.mentions()),
            m.createdAt());
    }

    /** Up to {@code limit} messages before {@code before}, from {@code from} on, newest last, without hidden ones. */
    List<ChatMessage> history(String reader, UUID conversationId, long from, long before, int limit) {
        List<ChatMessage> newestFirst = db.query("select " + MESSAGE + MESSAGES + " where m.conversation_id = ?"
                + " and m.seq >= ? and m.seq < ?" + NOT_HIDDEN + " order by m.seq desc fetch first " + limit + " rows only",
            ChatStore::message, conversationId, from, before, reader);
        return newestFirst.reversed();
    }

    /**
     * Messages in the account's conversations written in transaction {@code since} or later, by
     * transaction, conversation and seq, after {@code after} when paging.
     */
    List<Changed> changedMessages(String account, String since, Cursor.Position after, int limit) {
        String page = after == null ? "" : " and (m.changed_in, m.conversation_id, m.seq) > (?::xid8, ?, ?)";
        String sql = "select " + MESSAGE + ", m.changed_in::text as changed" + MESSAGES
            + " join chat_members me on me.conversation_id = m.conversation_id and me.account = ?"
            + " where me.left_at is null and m.seq >= me.visible_from and m.changed_in >= ?::xid8" + NOT_HIDDEN + page
            + " order by m.changed_in, m.conversation_id, m.seq fetch first " + limit + " rows only";
        return after == null
            ? db.query(sql, ChatStore::changed, account, since, account)
            : db.query(sql, ChatStore::changed, account, since, account, after.transaction(), after.conversationId(),
                after.seq());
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
    List<UUID> hiddenSince(String account, String since) {
        return db.query("select message_id from chat_hidden where account = ? and changed_in >= ?::xid8"
            + " order by changed_in, message_id", row -> row.getObject("message_id", UUID.class), account, since);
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
        db.update("insert into chat_message_versions (message_id, version, text, replaced_at) select ?,"
            + " coalesce(max(version), 0) + 1, ?, ? from chat_message_versions where message_id = ?",
            messageId, Sql.typed(text, "text"), at, messageId);
    }

    void edit(UUID messageId, String text, List<String> mentions, Instant at) {
        db.update("update chat_messages set text = ?, mentions = ?, edited_at = ?, changed_in = pg_current_xact_id()"
            + " where id = ?", text, Sql.array("text", mentions), at, messageId);
    }

    /** Deletes a message for everyone: its text, mentions, reactions and files go, and its seq stays. */
    void delete(UUID messageId, Instant at) {
        db.update("update chat_messages set text = null, mentions = '{}', deleted_at = ?, changed_in = pg_current_xact_id()"
            + " where id = ?", at, messageId);
        db.update("delete from chat_reactions where message_id = ?", messageId);
    }

    /** Marks a message changed, so a sync returns it again. */
    void touch(UUID messageId) {
        db.update("update chat_messages set changed_in = pg_current_xact_id() where id = ?", messageId);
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

    // Rows

    /** A message, plus the transaction that wrote it, for paging a sync. */
    record Changed(ChatMessage message, String transaction) {
    }

    private static Changed changed(ResultSet row) throws SQLException {
        return new Changed(message(row), row.getString("changed"));
    }

    private static ChatMessage message(ResultSet row) throws SQLException {
        UUID replyTo = row.getObject("reply_to", UUID.class);
        Quote quote = replyTo == null || row.getObject("q_sender") == null ? null
            : new Quote(replyTo, row.getLong("q_seq"), row.getString("q_sender"), row.getString("q_text"),
                row.getObject("q_deleted") != null);
        return new ChatMessage(row.getObject("id", UUID.class), row.getObject("conversation_id", UUID.class),
            row.getLong("seq"), row.getString("sender"), row.getString("client_id"), Type.valueOf(row.getString("type")),
            row.getString("text"), row.getString("about"), quote, strings(row.getArray("mentions")), List.of(), List.of(),
            at(row, "created_at"), at(row, "edited_at"), at(row, "deleted_at"));
    }

    private static AttachmentRow attachmentRow(ResultSet row) throws SQLException {
        return new AttachmentRow(new Attachment(row.getObject("id", UUID.class), row.getObject("conversation_id", UUID.class),
            row.getString("name"), row.getString("content_type"), row.getLong("size")), row.getString("uploader"),
            row.getObject("message_id", UUID.class), row.getString("storage_key"), row.getBoolean("uploaded"));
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
                row.getString("lm_client_id"), Type.valueOf(row.getString("lm_type")), row.getString("lm_text"),
                row.getString("lm_about"), null, List.of(), List.of(), List.of(), at(row, "lm_created_at"),
                at(row, "lm_edited_at"), at(row, "lm_deleted_at"));
        Long othersDelivered = nullableLong(row, "others_delivered");
        Long othersRead = row.getBoolean("i_show_reads") ? nullableLong(row, "others_read") : null;
        return new Conversation(id, Kind.valueOf(row.getString("kind")), row.getString("title"), row.getString("other"),
            row.getInt("member_count"), Role.valueOf(row.getString("role")), lastSeq, last,
            left ? 0 : Math.max(0, lastSeq - read), left ? 0 : row.getLong("mention_count"), row.getLong("delivered_up_to"), read, othersDelivered, othersRead, left,
            at(row, "created_at"), at(row, "last_message_at"));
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
