-- unique_bookmark_urls
-- Drafted by `marlin g migration` from the difference between the @Table records and db/schema.json.
-- Review every statement: Flyway applies it once each, at startup, and nothing here is undone.
-- Foreign keys, indexes and constraints beyond enum checks aren't drafted; add the ones you need.
-- @Unique on Bookmark.url. On a large table, use `create index concurrently` in a migration of its own.
create unique index bookmarks_url_key on bookmarks (url);
