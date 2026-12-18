-- Table for the {{plural}} resource. Flyway applies it when the app starts.
create table {{table}} (
    id          uuid primary key,
    name        varchar(200) not null,
    version     bigint not null default 0,
    created_at  timestamp with time zone not null default now(),
    updated_at  timestamp with time zone not null default now()
);
