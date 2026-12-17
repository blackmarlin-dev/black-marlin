-- Table for the {{plural}} resource. Applied by the migration runner (Flyway integration planned).
create table {{table}} (
    id          uuid primary key,
    name        varchar(200) not null,
    created_at  timestamp with time zone not null default now()
);
