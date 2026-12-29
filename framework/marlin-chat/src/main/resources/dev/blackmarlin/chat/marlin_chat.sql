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
    created_at       timestamp with time zone not null default now(),
    changed_in       xid8 not null default pg_current_xact_id(),
    unique (conversation_id, seq)
);

create unique index chat_messages_client on chat_messages (conversation_id, sender, client_id);
create index chat_messages_changed on chat_messages (changed_in);
create index chat_conversations_changed on chat_conversations (changed_in);

create table chat_accounts (
    account             varchar(200) primary key,
    -- false hides this account's reads from others, and others' reads from it.
    show_read_receipts  boolean not null default true,
    last_seen_at        timestamp with time zone
);
