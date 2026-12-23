package com.example.tsshop.orders.controller;

import dev.blackmarlin.annotations.Changes;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Reads;
import java.util.concurrent.atomic.AtomicInteger;

/** Two paths that share data, so only their cache tags tell the client one changes the other. */
@Public
@Controller
public class StockController {

    public record Level(int left) {
    }

    private final AtomicInteger left = new AtomicInteger(10);

    @Get("/stock")
    @Reads("stock")
    public Level level() {
        return new Level(left.get());
    }

    @Post("/checkout")
    @Changes("stock")
    public Level checkout() {
        return new Level(left.decrementAndGet());
    }
}
