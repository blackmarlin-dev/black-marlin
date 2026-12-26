package com.example.shelf.hello.controller;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;

// Routes are denied by default: each says who may call it with @Public, @Authenticated,
// @Roles(...) or @Permission(...).
@Public
@Controller("/hello")
public class HelloController {

    public record Greeting(String message) {
    }

    @Get
    public Greeting hello(@Query("name") String name) {
        return new Greeting("Hello, " + (name == null ? "world" : name) + "!");
    }

    @Get("/{name}")
    public Greeting helloTo(@Param String name) {
        return new Greeting("Hello, " + name + "!");
    }
}
