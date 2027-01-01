-- marlin-notifications (ADR 0101): each account's notifications, what was sent for each, and the
-- account's settings.
--
-- Every notification is a row in notifications, the account's inbox, whatever channels it also
-- goes to. Each channel it's sent to gets a row in notification_deliveries with its status.

create table notifications (
    id            uuid primary key,
    account       varchar(200) not null,
    type          varchar(100) not null,
    -- What it's about, such as one conversation: muting the key mutes it, and a newer unread
    -- notification with the key replaces this one. Null for none.
    key           varchar(200),
    title         varchar(500) not null,
    body          text,
    link          varchar(2000),
    image         varchar(2000),
    -- The notification's record, as JSON.
    data          jsonb not null,
    -- How many notifications with its key it stands for, itself included.
    count         integer not null default 1,
    created_at    timestamp with time zone not null default now(),
    read_at       timestamp with time zone,
    -- The newer notification with the same key that took its place in the inbox.
    replaced_by   uuid,
    -- When the sender withdrew it: it's read, and what's still waiting isn't sent.
    withdrawn_at  timestamp with time zone,
    -- After this, what's still waiting isn't sent. Null: no limit.
    expires_at    timestamp with time zone
);

create index notifications_inbox on notifications (account, created_at desc, id desc) where replaced_by is null;
create index notifications_unread on notifications (account) where read_at is null and replaced_by is null;
create index notifications_key on notifications (account, key) where key is not null and read_at is null;

create table notification_deliveries (
    id               uuid primary key,
    notification_id  uuid not null references notifications (id) on delete cascade,
    account          varchar(200) not null,
    type             varchar(100) not null,
    channel          varchar(32) not null,
    -- QUEUED, SENT, DELIVERED, READ, CLICKED, FAILED, BOUNCED, SKIPPED or EXPIRED.
    status           varchar(16) not null,
    -- Why it was skipped, held or failed, or which digest it went in.
    reason           varchar(500),
    -- The provider's id for what it sent, such as FCM's message name.
    provider_id      varchar(500),
    -- For a QUEUED delivery: when it's sent, after its delay or in a digest.
    due_at           timestamp with time zone,
    -- Whether it waits for a digest rather than its own send.
    gathered         boolean not null default false,
    created_at       timestamp with time zone not null default now(),
    updated_at       timestamp with time zone not null default now(),
    sent_at          timestamp with time zone,
    delivered_at     timestamp with time zone,
    read_at          timestamp with time zone
);

create index notification_deliveries_of on notification_deliveries (notification_id);
create index notification_deliveries_sent on notification_deliveries (account, channel, sent_at) where sent_at is not null;
create index notification_deliveries_due on notification_deliveries (account, channel, due_at) where status = 'QUEUED'
    and due_at is not null;

-- An account's choice for a type on a channel. Without a row, or with nulls, the type's defaults:
-- its channels on, and the first frequency it offers.
create table notification_preferences (
    account    varchar(200) not null,
    type       varchar(100) not null,
    channel    varchar(32) not null,
    enabled    boolean,
    -- INSTANT, HOURLY, DAILY or WEEKLY.
    frequency  varchar(16),
    primary key (account, type, channel)
);

create table notification_settings (
    account        varchar(200) primary key,
    -- For quiet hours and digests, such as Africa/Lagos. Null: UTC.
    time_zone      varchar(64),
    snoozed_until  timestamp with time zone,
    -- When daily and weekly digests go, in the account's time zone. Null: 08:00.
    digest_at      time,
    -- The day weekly digests go, such as MONDAY. Null: Monday.
    digest_day     varchar(9)
);

-- A daily window when a channel holds notifications, in the account's time zone.
create table notification_quiet_hours (
    account     varchar(200) not null,
    channel     varchar(32) not null,
    starts_at   time not null,
    ends_at     time not null,
    primary key (account, channel)
);

create table notification_mutes (
    account  varchar(200) not null,
    key      varchar(200) not null,
    -- Null: muted for good.
    until    timestamp with time zone,
    primary key (account, key)
);

-- At most per_day notifications a day on a channel, for the account; the rest go in the next
-- daily digest.
create table notification_caps (
    account  varchar(200) not null,
    channel  varchar(32) not null,
    per_day  integer not null,
    primary key (account, channel)
);

-- A channel whose address bounced: it's skipped until the bounce is cleared.
create table notification_bounces (
    account     varchar(200) not null,
    channel     varchar(32) not null,
    reason      varchar(500) not null,
    bounced_at  timestamp with time zone not null,
    primary key (account, channel)
);
