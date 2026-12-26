-- Accounts, refresh tokens and issued API keys for marlin-accounts. Passwords are Argon2id hashes
-- in PHC format; refresh tokens and API keys are stored as SHA-256 hashes, never as usable values.
-- Second factors are in marlin_mfa.sql, which `marlin add mfa` copies.

create table marlin_accounts (
    id varchar(36) primary key,
    email varchar(254) not null unique,
    password_hash varchar(200) not null,
    -- Space-separated role names, put into access tokens. marlin-access can grant more.
    roles varchar(2000) not null default '',
    created_at timestamp with time zone not null,
    failed_sign_ins integer not null default 0,
    locked_until timestamp with time zone,
    disabled boolean not null default false
);

-- One family per sign-in. Each refresh replaces the token; using a replaced token again revokes
-- the whole family.
create table marlin_refresh_tokens (
    hash varchar(80) primary key,
    family varchar(64) not null,
    account_id varchar(36) not null references marlin_accounts (id) on delete cascade,
    expires_at timestamp with time zone not null,
    used_at timestamp with time zone,
    revoked boolean not null default false,
    -- How and when the sign-in happened (the amr and auth_time claims), for the tokens refreshes issue.
    amr varchar(100) not null default '',
    auth_time timestamp with time zone
);

create index marlin_refresh_tokens_family on marlin_refresh_tokens (family);
create index marlin_refresh_tokens_account on marlin_refresh_tokens (account_id);

create table marlin_api_keys (
    id varchar(36) primary key,
    hash varchar(80) not null unique,
    name varchar(200) not null,
    subject varchar(200) not null,
    roles varchar(2000) not null default '',
    permissions varchar(4000) not null default '',
    created_at timestamp with time zone not null,
    expires_at timestamp with time zone,
    revoked_at timestamp with time zone
);
