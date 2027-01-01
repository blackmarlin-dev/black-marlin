-- marlin-notifications (ADR 0101): each account's notifications, what was sent for each, and the
-- account's settings.
--
-- Every notification is a row in notifications, the account's inbox, whatever channels it also
-- goes to. Each channel it's sent to gets a row in notification_deliveries with its status.

create table notifications (
    id          uuid primary key,
    account     varchar(200) not null,
    type        varchar(100) not null,
    -- What it's about, such as one conversation: muting the key mutes it. Null for none.
    key         varchar(200),
    title       varchar(500) not null,
    body        text,
    link        varchar(2000),
    image       varchar(2000),
    -- The notification's record, as JSON.
    data        jsonb not null,
    created_at  timestamp with time zone not null default now(),
    read_at     timestamp with time zone
);

create index notifications_inbox on notifications (account, created_at desc, id desc);
create index notifications_unread on notifications (account) where read_at is null;

create table notification_deliveries (
    id               uuid primary key,
    notification_id  uuid not null references notifications (id) on delete cascade,
    channel          varchar(32) not null,
    -- QUEUED, SENT, DELIVERED, READ, FAILED or SKIPPED.
    status           varchar(16) not null,
    -- Why it was skipped, held or failed.
    reason           varchar(500),
    -- The provider's id for what it sent, such as FCM's message name.
    provider_id      varchar(500),
    created_at       timestamp with time zone not null default now(),
    updated_at       timestamp with time zone not null default now()
);

create index notification_deliveries_of on notification_deliveries (notification_id);

-- A channel an account turned on or off for a type. Without a row, the type's channels apply.
create table notification_preferences (
    account  varchar(200) not null,
    type     varchar(100) not null,
    channel  varchar(32) not null,
    enabled  boolean not null,
    primary key (account, type, channel)
);

create table notification_settings (
    account        varchar(200) primary key,
    -- For quiet hours, such as Africa/Lagos. Null: UTC.
    time_zone      varchar(64),
    snoozed_until  timestamp with time zone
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
