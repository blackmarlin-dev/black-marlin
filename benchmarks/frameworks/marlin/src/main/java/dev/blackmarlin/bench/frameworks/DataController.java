package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.validation.NotNull;
import dev.blackmarlin.validation.Positive;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** The data suite's routes (ADR 0088), through marlin-data's repository as its guides show. */
@Controller("/data")
@Public
public class DataController {

    public record NewOrder(@Positive int customerId, @NotNull @Positive BigDecimal total) {
    }

    private final PurchaseOrders orders;

    public DataController(PurchaseOrders orders) {
        this.orders = orders;
    }

    @Get("/order")
    public PurchaseOrder find() {
        return orders.getById(randomId());
    }

    @Get("/orders")
    public List<PurchaseOrder> newest(@Query String status) {
        return orders.findTop50ByStatusOrderByCreatedAtDesc(status);
    }

    @Post("/orders")
    @Status(201)
    public PurchaseOrder create(@Body NewOrder order) {
        return orders.insert(new PurchaseOrder(null, order.customerId(), "NEW", order.total(), 0, null));
    }

    /** Reads an order and writes it back with a new total; a stale version answers 409. */
    @Put("/order")
    public PurchaseOrder update() {
        PurchaseOrder order = orders.getById(randomId());
        return orders.update(order.withTotal(BigDecimal.valueOf(ThreadLocalRandom.current().nextInt(1, 100_000), 2)));
    }

    private static long randomId() {
        return ThreadLocalRandom.current().nextLong(1, 100_001);
    }
}
