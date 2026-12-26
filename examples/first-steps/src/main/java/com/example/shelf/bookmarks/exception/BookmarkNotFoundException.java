package com.example.shelf.bookmarks.exception;

import dev.blackmarlin.core.http.HttpStatusException;
import java.util.UUID;

public class BookmarkNotFoundException extends HttpStatusException {

    private static final long serialVersionUID = 1L;

    public BookmarkNotFoundException(UUID id) {
        super(404, "Bookmark " + id + " not found");
    }
}
