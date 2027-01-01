create table tickets (
    id uuid primary key,
    number text not null,
    email text not null,
    status text not null,
    urgent boolean not null,
    total numeric(12, 2) not null,
    note bytea,
    tenant_id text not null,
    created_at timestamptz not null
);

create table refunds (
    id bigint generated always as identity primary key,
    reason text not null,
    created_at timestamptz not null
);
