-- Feature flags that change at runtime, for marlin-flags (ADR 0060). Flags in configuration are
-- fixed for a deployment and aren't stored here.

create table marlin_flags (
    name varchar(200) primary key,
    description varchar(500) not null default '',
    -- false turns the flag off for everyone, whatever else it says.
    enabled boolean not null default true,
    -- On for every caller.
    everyone boolean not null default false,
    -- On for these accounts, roles and tenants: values separated by commas.
    accounts text not null default '',
    roles text not null default '',
    tenants text not null default '',
    -- On for this percentage of accounts, picked by a stable hash of the flag and the account.
    percentage integer not null default 0,
    -- Whether the TypeScript client's flags() lists it.
    client boolean not null default true,
    updated_at timestamp with time zone not null,
    -- Who changed it last: the signed-in caller's subject, or empty.
    updated_by varchar(255) not null default ''
);
