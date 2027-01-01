-- marlin-chat (ADR 0099): conversations, their members and their messages.
--
-- Each message has a sequence number in its conversation (seq), which orders it. Each member
-- keeps two numbers, delivered_up_to and read_up_to: the highest seq their devices have received
-- and shown. Unread is the conversation's last_seq minus read_up_to.
--
-- changed_in is the transaction that last wrote a row. GET /chat/sync returns what changed after
-- a cursor built from it, so a client that was offline catches up without missing a message
-- that committed late.

create table chat_conversations (
    id               uuid primary key,
    kind             varchar(16) not null,
    title            varchar(200),
    -- The tenant it belongs to, when the app has tenants; null otherwise.
    tenant           varchar(200),
    -- The two accounts of a direct conversation, sorted, so a pair has one conversation.
    direct_key       varchar(420) unique,
    created_by       varchar(200) not null,
    created_at       timestamp with time zone not null default now(),
    last_seq         bigint not null default 0,
    last_message_at  timestamp with time zone,
    changed_in       xid8 not null default pg_current_xact_id()
);

create table chat_members (
    conversation_id  uuid not null references chat_conversations (id),
    account          varchar(200) not null,
    -- OWNER (one per group), ADMIN or MEMBER.
    role             varchar(16) not null,
    joined_at        timestamp with time zone not null default now(),
    -- The first seq the member sees: messages from before they joined stay hidden.
    visible_from     bigint not null default 1,
    left_at          timestamp with time zone,
    delivered_up_to  bigint not null default 0,
    read_up_to       bigint not null default 0,
    changed_in       xid8 not null default pg_current_xact_id(),
    primary key (conversation_id, account)
);

create index chat_members_account on chat_members (account, conversation_id);
create index chat_members_changed on chat_members (changed_in);

create table chat_messages (
    id               uuid primary key,
    conversation_id  uuid not null references chat_conversations (id),
    seq              bigint not null,
    sender           varchar(200) not null,
    -- The sender's own id for the message: a retry with the same one isn't sent twice.
    client_id        varchar(64),
    -- TEXT, or what happened to the conversation: CREATED, ADDED, REMOVED, LEFT, RENAMED, ROLE.
    type             varchar(16) not null,
    text             text,
    -- The account an ADDED, REMOVED, LEFT or ROLE message is about.
    about            varchar(200),
    -- The text, encrypted, instead of text when marlin.chat.encrypt is on.
    text_sealed      bytea,
    -- The message this one replies to, and the accounts it mentions.
    reply_to         uuid,
    mentions         text[],
    -- The first message of the thread this one is in; null in the main conversation.
    thread_root      uuid,
    -- On a thread's first message: how many replies it has, and when the latest came.
    reply_count      int not null default 0,
    last_reply_at    timestamp with time zone,
    -- For GET /chat/search; empty while messages are encrypted.
    search           tsvector generated always as (to_tsvector('simple', coalesce(text, ''))) stored,
    created_at       timestamp with time zone not null default now(),
    edited_at        timestamp with time zone,
    -- Deleted for everyone: the text is gone, and the row keeps its seq as a placeholder.
    deleted_at       timestamp with time zone,
    changed_in       xid8 not null default pg_current_xact_id(),
    unique (conversation_id, seq)
);

create unique index chat_messages_client on chat_messages (conversation_id, sender, client_id);
create index chat_messages_changed on chat_messages (changed_in);
create index chat_conversations_changed on chat_conversations (changed_in);
create index chat_messages_thread on chat_messages (thread_root, seq) where thread_root is not null;
-- For marlin.chat.rate (messages per account per minute) and marlin.chat.retention.
create index chat_messages_sender on chat_messages (sender, created_at);
create index chat_messages_created on chat_messages (created_at);
create index chat_messages_search on chat_messages using gin (search);

create table chat_accounts (
    account             varchar(200) primary key,
    -- false hides this account's reads from others, and others' reads from it.
    show_read_receipts  boolean not null default true,
    last_seen_at        timestamp with time zone
);

-- Earlier texts of edited and deleted messages, kept for moderators, never shown to members.
create table chat_message_versions (
    message_id   uuid not null references chat_messages (id) on delete cascade,
    version      int not null,
    text         text,
    text_sealed  bytea,
    replaced_at  timestamp with time zone not null,
    primary key (message_id, version)
);

-- Messages an account deleted for itself only.
create table chat_hidden (
    message_id       uuid not null references chat_messages (id) on delete cascade,
    account          varchar(200) not null,
    conversation_id  uuid not null,
    changed_in       xid8 not null default pg_current_xact_id(),
    primary key (message_id, account)
);

create index chat_hidden_account on chat_hidden (account, changed_in);

create table chat_reactions (
    message_id  uuid not null references chat_messages (id) on delete cascade,
    account     varchar(200) not null,
    emoji       varchar(64) not null,
    created_at  timestamp with time zone not null default now(),
    primary key (message_id, account, emoji)
);

-- Files sent in messages. message_id stays null from the upload until the message is sent.
create table chat_attachments (
    id               uuid primary key,
    conversation_id  uuid not null references chat_conversations (id),
    uploader         varchar(200) not null,
    message_id       uuid references chat_messages (id) on delete cascade,
    name             varchar(255) not null,
    content_type     varchar(200) not null,
    size             bigint not null,
    -- The file's key in the app's storage.
    storage_key      varchar(500) not null,
    -- false while a signed upload link is out and the file may not be there yet.
    uploaded         boolean not null,
    created_at       timestamp with time zone not null default now()
);

create index chat_attachments_message on chat_attachments (message_id);
create index chat_attachments_unsent on chat_attachments (created_at) where message_id is null;

-- How far each account has read each thread it opened.
create table chat_thread_reads (
    conversation_id  uuid not null,
    root             uuid not null references chat_messages (id) on delete cascade,
    account          varchar(200) not null,
    read_up_to       bigint not null,
    primary key (root, account)
);

-- Accounts an account blocked: they can't start a direct conversation with it or send in one.
create table chat_blocks (
    account     varchar(200) not null,
    blocked     varchar(200) not null,
    created_at  timestamp with time zone not null default now(),
    primary key (account, blocked)
);

-- Messages reported to moderators, with the text as it was when reported.
create table chat_reports (
    id               uuid primary key,
    conversation_id  uuid not null references chat_conversations (id),
    message_id       uuid not null,
    reporter         varchar(200) not null,
    reason           varchar(500),
    sender           varchar(200) not null,
    text             text,
    created_at       timestamp with time zone not null default now(),
    resolved_at      timestamp with time zone,
    resolved_by      varchar(200),
    resolution       varchar(500),
    unique (message_id, reporter)
);

create index chat_reports_open on chat_reports (created_at) where resolved_at is null;

create table chat_pins (
    conversation_id  uuid not null references chat_conversations (id),
    message_id       uuid not null references chat_messages (id) on delete cascade,
    pinned_by        varchar(200) not null,
    pinned_at        timestamp with time zone not null default now(),
    primary key (conversation_id, message_id)
);
