-- Each bookmark belongs to the account that saved it.

-- Bookmarks saved before accounts existed belong to nobody: remove them.
delete from bookmarks;

alter table bookmarks
    add column owner_id varchar(36) not null references marlin_accounts (id) on delete cascade;

-- An account saves a link once; two accounts can save the same link.
drop index bookmarks_url_key;
create unique index bookmarks_owner_id_url_key on bookmarks (owner_id, url);
