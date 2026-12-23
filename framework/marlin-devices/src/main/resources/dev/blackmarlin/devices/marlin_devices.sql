-- The devices signed in to each account, for marlin-devices (ADR 0059). The client holds a random
-- device key; only its SHA-256 hash is stored. Everything but the times is declared by the client.

create table marlin_devices (
    id varchar(36) primary key,
    account_id varchar(36) not null references marlin_accounts (id) on delete cascade,
    key_hash varchar(80) not null,
    -- Such as "Chrome on macOS", which the user can rename.
    name varchar(100) not null,
    platform varchar(40),
    browser varchar(80),
    os varchar(80),
    os_version varchar(80),
    app_version varchar(80),
    model varchar(120),
    manufacturer varchar(120),
    screen varchar(40),
    timezone varchar(80),
    language varchar(40),
    biometrics boolean,
    emulator boolean,
    rooted boolean,
    first_seen_at timestamp with time zone not null,
    last_seen_at timestamp with time zone not null,
    trusted_until timestamp with time zone,
    signed_out_at timestamp with time zone,
    unique (account_id, key_hash)
);

create index marlin_devices_last_seen on marlin_devices (last_seen_at);

-- The sign-ins each device started: a refresh-token family or a session, ended when the device is
-- signed out.
create table marlin_device_sign_ins (
    device_id varchar(36) not null references marlin_devices (id) on delete cascade,
    family varchar(64),
    session_hash varchar(80),
    created_at timestamp with time zone not null
);

create index marlin_device_sign_ins_device on marlin_device_sign_ins (device_id);
