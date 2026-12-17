package com.example.support.orders;

import dev.blackmarlin.annotations.Injectable;
import java.util.Map;
import java.util.UUID;

/** Sample orders, kept in memory so the example runs without a database. */
@Injectable
public class OrdersService {

    public static final UUID SAMPLE_ID = UUID.fromString("5b1f6c2e-0d4a-4f8e-9c1b-7a2d3e4f5a60");

    private final Map<UUID, Order> orders = Map.of(
        SAMPLE_ID, new Order(SAMPLE_ID, "Ada", OrderStatus.SHIPPED, "DHL"),
        UUID.fromString("9e8d7c6b-5a49-4382-a1b0-c9d8e7f6a5b4"),
        new Order(UUID.fromString("9e8d7c6b-5a49-4382-a1b0-c9d8e7f6a5b4"), "Grace", OrderStatus.PACKED, null));

    public Order find(UUID id) {
        Order order = orders.get(id);
        if (order == null) {
            throw new IllegalArgumentException("No order with ID " + id);
        }
        return order;
    }
}
