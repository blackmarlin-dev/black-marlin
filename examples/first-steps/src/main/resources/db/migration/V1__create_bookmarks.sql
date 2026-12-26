-- Table for the bookmarks resource. Flyway applies it when the app starts.
create table bookmarks (
    id          uuid primary key,
    url         text not null,
    title       varchar(200) not null,
    note        text,
    version     bigint not null default 0,
    created_at  timestamp with time zone not null default now(),
    updated_at  timestamp with time zone not null default now()
);
