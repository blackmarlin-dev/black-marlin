-- Second factors for marlin-accounts (ADR 0026, 0072), which `marlin add mfa` copies: authenticator
-- apps, phones for SMS codes and recovery codes. Recovery codes are stored as SHA-256 hashes; TOTP
-- secrets and phones are AES-GCM ciphertext under the marlin.encryption keys, never plain values.
-- Codes sent by email or SMS are kept in marlin_one_time_codes (marlin-otp).

create table marlin_second_factors (
    account_id varchar(36) primary key references marlin_accounts (id) on delete cascade,
    totp_secret bytea,
    totp_enabled_at timestamp with time zone,
    -- The last 30-second step that signed in, so a code works once.
    totp_last_step bigint not null default 0,
    email_codes boolean not null default false,
    phone bytea,
    phone_verified_at timestamp with time zone
);

create table marlin_recovery_codes (
    account_id varchar(36) not null references marlin_accounts (id) on delete cascade,
    hash varchar(80) not null,
    used_at timestamp with time zone,
    primary key (account_id, hash)
);
