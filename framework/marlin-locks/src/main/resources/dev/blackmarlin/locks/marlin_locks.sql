-- Locks for app code (marlin-locks): one row per lock name. The token grows with each new holder
-- and is kept after release, so fencing tokens never repeat.
create table marlin_locks (
    name        text primary key,
    owner       text,
    lease_until timestamptz not null,
    token       bigint not null
);
