package com.example.hello.users;

import com.example.hello.auth.ApiKeyGuard;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Idempotent;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.annotations.UseGuards;
import dev.blackmarlin.validation.Email;
import java.util.List;
import java.util.UUID;

@Controller("/users")
public class UsersController {

    private final UsersService users;

    public UsersController(UsersService users) {
        this.users = users;
    }

    @Get
    public List<User> findAll(@Query("email") @Email String email) {
        List<User> all = users.findAll();
        return email == null ? all : all.stream().filter(u -> u.email().equalsIgnoreCase(email)).toList();
    }

    @Get("/{id}")
    public User findOne(@Param UUID id) {
        return users.findById(id);
    }

    /** A retry with the same Idempotency-Key gets the created user again instead of a 409. */
    @Post
    @Status(201)
    @UseGuards(ApiKeyGuard.class)
    @Idempotent(required = false)
    public User create(@Body CreateUserRequest request) {
        return users.create(request);
    }
}
