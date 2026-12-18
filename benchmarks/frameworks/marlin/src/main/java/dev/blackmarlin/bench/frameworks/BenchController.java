package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Positive;
import dev.blackmarlin.validation.Size;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** The five routes every app in benchmarks/frameworks serves, written the way Marlin's guides show. */
@Controller
@Public
public class BenchController {

    public record Message(String message) {
    }

    public record OrderLine(@NotBlank String sku, @Positive int quantity) {
    }

    public record CreateOrder(@NotBlank @Size(max = 64) String customer, @Size(min = 1, max = 50) List<OrderLine> lines) {
    }

    public record Order(UUID id, String customer, int items) {
    }

    private final Worlds worlds;

    public BenchController(Worlds worlds) {
        this.worlds = worlds;
    }

    /** A returned String is written as JSON, so plain text goes through the context. */
    @Get("/plaintext")
    public void plaintext(Context ctx) {
        ctx.text("Hello, World!");
    }

    @Get("/json")
    public Message json() {
        return new Message("Hello, World!");
    }

    @Post("/orders")
    @Status(201)
    public Order create(@Body CreateOrder request) {
        return new Order(UUID.randomUUID(), request.customer(), request.lines().size());
    }

    @Get("/db")
    public World db() {
        return worlds.getById(randomId());
    }

    @Get("/queries")
    public List<World> queries(@Query Integer count) {
        int n = count == null ? 1 : Math.clamp(count, 1, 500);
        List<World> result = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            result.add(worlds.getById(randomId()));
        }
        return result;
    }

    private static int randomId() {
        return ThreadLocalRandom.current().nextInt(1, 10_001);
    }
}
