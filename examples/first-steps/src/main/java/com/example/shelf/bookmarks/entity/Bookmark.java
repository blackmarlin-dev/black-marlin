package com.example.shelf.bookmarks.entity;

import dev.blackmarlin.data.CreatedAt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import dev.blackmarlin.data.Unique;
import dev.blackmarlin.data.UpdatedAt;
import dev.blackmarlin.data.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * A saved link, owned by the account that saved it. Components map to snake_case columns; the
 * database sets the id (a UUIDv7 when null), the timestamps and the version.
 */
@Table("bookmarks")
@Unique({"ownerId", "url"})
public record Bookmark(
    @Id UUID id,
    String ownerId,
    String url,
    String title,
    String note,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public static Bookmark of(String ownerId, String url, String title, String note) {
        return new Bookmark(null, ownerId, url, title, note, 0, null, null);
    }

    public Bookmark withDetails(String url, String title, String note) {
        return new Bookmark(id, ownerId, url, title, note, version, createdAt, updatedAt);
    }
}
