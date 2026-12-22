package dev.blackmarlin.kafka.chain;

import dev.blackmarlin.annotations.UseInterceptors;
import dev.blackmarlin.kafka.Consumer;
import dev.blackmarlin.kafka.app.OrderPlaced;
import dev.blackmarlin.kafka.app.Shipment;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Consumers with interceptors (ADR 0050): the class's on both, Stamp only on orders. */
@UseInterceptors(SkipTestOrders.class)
public class Ledger {

    public final List<String> booked = new CopyOnWriteArrayList<>();

    @Consumer(group = "ledger")
    @UseInterceptors(Stamp.class)
    public void on(OrderPlaced order) {
        booked.add(order.customer());
    }

    @Consumer(group = "ledger")
    public void shipped(Shipment shipment) {
        booked.add("shipment");
    }
}
