-- Cookie sessions for marlin-accounts (DatabaseSessionStore). The cookie holds a random id; only
-- its SHA-256 hash is stored.

create table marlin_sessions (
    id_hash varchar(80) primary key,
    subject varchar(200) not null,
    roles varchar(2000) not null default '',
    permissions varchar(4000) not null default '',
    csrf_token varchar(64) not null,
    created_at timestamp with time zone not null,
    last_seen_at timestamp with time zone not null,
    expires_at timestamp with time zone not null,
    -- How the session signed in (the amr claim): "pwd", or "pwd otp mfa" after a second factor.
    amr varchar(100) not null default ''
);

create index marlin_sessions_subject on marlin_sessions (subject);
create index marlin_sessions_expires on marlin_sessions (expires_at);
