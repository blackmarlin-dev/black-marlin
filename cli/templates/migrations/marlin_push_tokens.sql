-- marlin-firebase: the devices each account receives push messages on (ADR 0063). A token is an
-- FCM registration token from the client SDK; it belongs to one account at a time.
create table marlin_push_tokens (
    token varchar(512) primary key,
    -- The account's id: a marlin-accounts id, or a Firebase uid.
    account_id varchar(128) not null,
    -- What the client said it is: android, ios or web.
    platform varchar(20),
    created_at timestamp with time zone not null
);

create index marlin_push_tokens_account on marlin_push_tokens (account_id);
