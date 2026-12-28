package dev.blackmarlin.kafka.app;

import dev.blackmarlin.kafka.Consumer;
import dev.blackmarlin.kafka.EventContext;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Records what it consumes. Customer "flaky" fails twice, then works; "broken" always fails; "gone" throws
 * {@link CustomerGone}, which isn't retryable.
 */
public class Billing {

    /** What a consumer saw: the event, its context, and the tenant it ran for. */
    public record Seen(Object event, EventContext context, String tenant, dev.blackmarlin.core.tracing.TraceContext trace) {
    }

    public final BlockingQueue<Seen> seen = new LinkedBlockingQueue<>();
    private final TestScope scope;

    public Billing(TestScope scope) {
        this.scope = scope;
    }

    @Consumer(attempts = 3)
    public void on(OrderPlaced event, EventContext context) {
        if (event.customer().equals("gone")) {
            throw new CustomerGone(event.customer());
        }
        if (event.customer().equals("broken") || event.customer().equals("flaky") && context.attempt() < 3) {
            throw new IllegalStateException("billing is down for " + event.customer());
        }
        seen.add(new Seen(event, context, scope.dataScope(),
            dev.blackmarlin.core.tracing.TraceContext.current().orElse(null)));
    }

    @Consumer
    public void shipped(Shipment shipment, EventContext context) {
        seen.add(new Seen(shipment, context, scope.dataScope(),
            dev.blackmarlin.core.tracing.TraceContext.current().orElse(null)));
    }
}
