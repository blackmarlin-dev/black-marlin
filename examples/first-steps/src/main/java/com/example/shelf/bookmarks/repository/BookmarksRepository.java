package com.example.shelf.bookmarks.repository;

import com.example.shelf.bookmarks.entity.Bookmark;
import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import dev.blackmarlin.data.Sort;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Bookmarks in the bookmarks table. Black Marlin generates the implementation at build time,
 * including the queries below, which it reads from their names.
 */
@Repository
public interface BookmarksRepository extends CrudRepository<Bookmark, UUID> {

    List<Bookmark> findByOwnerId(String ownerId, Sort sort);

    Optional<Bookmark> findByIdAndOwnerId(UUID id, String ownerId);

    long deleteByIdAndOwnerId(UUID id, String ownerId);
}
