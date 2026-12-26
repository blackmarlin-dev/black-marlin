package com.example.shelf.bookmarks;

import com.example.shelf.bookmarks.controller.BookmarksController;
import com.example.shelf.bookmarks.repository.BookmarksRepository;
import com.example.shelf.bookmarks.service.BookmarksService;
import com.example.shelf.database.DatabaseModule;
import dev.blackmarlin.annotations.Module;

@Module(
    imports = DatabaseModule.class,
    controllers = BookmarksController.class,
    providers = {BookmarksService.class, BookmarksRepository.class},
    exports = BookmarksService.class
)
public final class BookmarksModule {
}
