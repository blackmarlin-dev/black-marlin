package com.example.shelf;

import com.example.shelf.accounts.AccountsModule;
import com.example.shelf.auth.AuthModule;
import com.example.shelf.bookmarks.BookmarksModule;
import com.example.shelf.hello.HelloModule;
import dev.blackmarlin.annotations.Module;

/** The root module. `marlin generate module` adds new modules to its imports. */
@Module(imports = {HelloModule.class, BookmarksModule.class, AuthModule.class, AccountsModule.class})
public final class AppModule {
}
