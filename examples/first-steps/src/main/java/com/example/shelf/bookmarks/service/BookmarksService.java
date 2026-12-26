package com.example.shelf.bookmarks.service;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import com.example.shelf.bookmarks.dto.UpdateBookmarkRequest;
import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.exception.BookmarkNotFoundException;
import com.example.shelf.bookmarks.repository.BookmarksRepository;
import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.data.Sort;
import java.util.List;
import java.util.UUID;

/** Each method takes the owner: an account only ever sees and changes its own bookmarks. */
@Injectable
public class BookmarksService {

    private final BookmarksRepository repository;

    public BookmarksService(BookmarksRepository repository) {
        this.repository = repository;
    }

    public List<Bookmark> findAll(String ownerId) {
        return repository.findByOwnerId(ownerId, Sort.by("createdAt"));
    }

    /** Someone else's bookmark is a 404, as if it didn't exist, so ids can't be probed. */
    public Bookmark findById(String ownerId, UUID id) {
        return repository.findByIdAndOwnerId(id, ownerId).orElseThrow(() -> new BookmarkNotFoundException(id));
    }

    public Bookmark create(String ownerId, CreateBookmarkRequest request) {
        return repository.insert(Bookmark.of(ownerId, request.url().trim(), request.title().trim(), request.note()));
    }

    public Bookmark update(String ownerId, UUID id, UpdateBookmarkRequest request) {
        Bookmark changed = findById(ownerId, id).withDetails(request.url().trim(), request.title().trim(), request.note());
        return repository.update(changed);
    }

    public void delete(String ownerId, UUID id) {
        if (repository.deleteByIdAndOwnerId(id, ownerId) == 0) {
            throw new BookmarkNotFoundException(id);
        }
    }
}
