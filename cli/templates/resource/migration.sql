-- Table for the {{plural}} resource. Flyway applies it when the app starts (marlin add postgres).
create table {{table}} (
    id          uuid primary key,
    name        varchar(200) not null,
    created_at  timestamp with time zone not null default now()
);
