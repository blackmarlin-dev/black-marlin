package com.example.support.support;

import com.example.support.orders.Order;
import com.example.support.orders.OrdersService;
import dev.blackmarlin.ai.Tool;
import dev.blackmarlin.ai.ToolSet;
import dev.blackmarlin.annotations.AgentTool;
import dev.blackmarlin.annotations.Injectable;
import java.util.List;
import java.util.UUID;

/**
 * Tools the support agent can call. {@link #tools()} is written by hand for now; once the
 * processor supports {@code @AgentTool}, it generates this adapter from the annotated methods.
 */
@Injectable
public class OrderTools implements ToolSet {

    private final OrdersService orders;

    public OrderTools(OrdersService orders) {
        this.orders = orders;
    }

    @AgentTool("Look up an order's status and carrier by its ID")
    public Order orderStatus(UUID orderId) {
        return orders.find(orderId);
    }

    @Override
    public List<Tool> tools() {
        return List.of(Tool.builder("order_status")
            .description("Look up an order's status and carrier by its ID")
            .param("orderId", "string", "The order's UUID", true)
            .handler(args -> orderStatus(UUID.fromString(String.valueOf(args.get("orderId")))))
            .build());
    }
}
