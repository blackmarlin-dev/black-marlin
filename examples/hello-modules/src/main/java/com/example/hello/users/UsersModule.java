package com.example.hello.users;

import com.example.hello.auth.AuthModule;
import dev.blackmarlin.annotations.Module;

@Module(
    imports = AuthModule.class,
    controllers = UsersController.class,
    providers = {UsersService.class, UsersRepository.class},
    exports = UsersService.class
)
public final class UsersModule {
}
