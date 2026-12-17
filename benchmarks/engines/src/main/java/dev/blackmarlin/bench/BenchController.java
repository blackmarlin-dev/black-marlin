package dev.blackmarlin.bench;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Positive;
import dev.blackmarlin.validation.Size;
import java.util.List;
import java.util.UUID;

/**
 * One route per kind of work. Each goes through the full pipeline: routing, parameter binding,
 * validation, JSON and problem-detail errors.
 */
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

    /** The smallest possible response. */
    @Get("/plaintext")
    public String plaintext() {
        return "Hello, World!";
    }

    /** A small JSON object. */
    @Get("/json")
    public Message json() {
        return new Message("Hello, World!");
    }

    /** A path parameter converted to a UUID. */
    @Get("/orders/{id}")
    public Order order(@Param UUID id) {
        return new Order(id, "acme", 3);
    }

    /** A JSON body parsed and validated, answered with 201. */
    @Post("/orders")
    @Status(201)
    public Order create(@Body CreateOrder request) {
        return new Order(UUID.randomUUID(), request.customer(), request.lines().size());
    }

    /**
     * Waits 10 ms, like a database call. With one virtual thread per request, throughput should
     * scale with concurrency instead of being capped by a thread pool.
     */
    @Get("/io")
    public Message io() throws InterruptedException {
        Thread.sleep(10);
        return new Message("done");
    }
}
