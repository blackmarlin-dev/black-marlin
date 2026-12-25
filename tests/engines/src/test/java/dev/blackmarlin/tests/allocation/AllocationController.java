package dev.blackmarlin.tests.allocation;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.validation.Max;
import dev.blackmarlin.validation.NotBlank;
import dev.blackmarlin.validation.Positive;
import dev.blackmarlin.validation.Size;
import java.util.List;
import java.util.UUID;

/** One route per kind of work, as in benchmarks/jmh: what the allocation test sends requests to. */
@Controller
@Public
public class AllocationController {

    public record Message(String message) {
    }

    public record OrderLine(@NotBlank String sku, @Positive int quantity) {
    }

    public record CreateOrder(@NotBlank @Size(max = 64) String customer, @Size(min = 1, max = 50) List<OrderLine> lines) {
    }

    public record Order(UUID id, String customer, int items) {
    }

    @Get("/plaintext")
    public String plaintext() {
        return "Hello, World!";
    }

    @Get("/json")
    public Message json() {
        return new Message("Hello, World!");
    }

    @Get("/orders/{id}")
    public Order order(@Param UUID id) {
        return new Order(id, "acme", 3);
    }

    @Get("/orders")
    public List<Order> orders(@Query @Positive @Max(100) int limit) {
        return List.of(new Order(new UUID(0, limit), "acme", limit));
    }

    @Post("/orders")
    @Status(201)
    public Order create(@Body CreateOrder request) {
        return new Order(new UUID(1, 2), request.customer(), request.lines().size());
    }
}
