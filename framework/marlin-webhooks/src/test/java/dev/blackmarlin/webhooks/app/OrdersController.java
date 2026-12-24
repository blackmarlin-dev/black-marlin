package dev.blackmarlin.webhooks.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.webhooks.Webhooks;
import java.util.List;
import java.util.Map;

/** Business logic that sends an event. */
@Public
@Controller("/orders")
public class OrdersController {

    private final Webhooks webhooks;

    public OrdersController(Webhooks webhooks) {
        this.webhooks = webhooks;
    }

    @Post("/{id}/pay")
    public List<String> pay(@Param String id) {
        return webhooks.send("order.paid", Map.of("order", id));
    }
}
