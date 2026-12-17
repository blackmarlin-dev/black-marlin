package com.example.hello;

import com.example.hello.users.UsersModule;
import dev.blackmarlin.annotations.Module;

/** The root module. Everything the app serves is reachable from here. */
@Module(imports = UsersModule.class)
public final class AppModule {
}
