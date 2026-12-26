package com.example.shelf.bookmarks.controller;

import com.example.shelf.bookmarks.dto.CreateBookmarkRequest;
import com.example.shelf.bookmarks.dto.UpdateBookmarkRequest;
import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.service.BookmarksService;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import java.util.List;
import java.util.UUID;

/** Signed-in callers only; each sees and changes only the bookmarks they saved. */
@Authenticated
@Controller("/bookmarks")
public class BookmarksController {

    private final BookmarksService service;

    public BookmarksController(BookmarksService service) {
        this.service = service;
    }

    @Get
    public List<Bookmark> findAll(@CurrentUser Principal caller) {
        return service.findAll(caller.subject());
    }

    @Get("/{id}")
    public Bookmark findOne(@CurrentUser Principal caller, @Param UUID id) {
        return service.findById(caller.subject(), id);
    }

    @Post
    @Status(201)
    public Bookmark create(@CurrentUser Principal caller, @Body CreateBookmarkRequest request) {
        return service.create(caller.subject(), request);
    }

    @Put("/{id}")
    public Bookmark update(@CurrentUser Principal caller, @Param UUID id, @Body UpdateBookmarkRequest request) {
        return service.update(caller.subject(), id, request);
    }

    @Delete("/{id}")
    @Status(204)
    public void delete(@CurrentUser Principal caller, @Param UUID id) {
        service.delete(caller.subject(), id);
    }
}
