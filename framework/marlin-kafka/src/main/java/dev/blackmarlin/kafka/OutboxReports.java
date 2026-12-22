package dev.blackmarlin.kafka;

import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.metrics.Metrics;
import java.time.Duration;
import java.util.function.Supplier;

/** The health check and metrics every outbox reports, whatever it keeps events in. */
final class OutboxReports {

    private OutboxReports() {
    }

    /**
     * Up with the waiting events, the oldest one's age in seconds and the parked events. A backlog
     * alone doesn't take the app out of service: keeping events while Kafka is away is what the
     * outbox is for.
     */
    static Health health(Outbox.Stats s) {
        return Health.up().with("waiting", s.waiting())
            .with("oldestSeconds", s.oldest().map(Duration::toSeconds).orElse(0L))
            .with("parked", s.parked());
    }

    static void register(Metrics metrics, Supplier<Outbox.Stats> stats) {
        metrics.gauge("kafka.outbox.waiting", "Events in the outbox waiting to be sent", "", () -> stats.get().waiting());
        metrics.gauge("kafka.outbox.oldest", "Age of the oldest event waiting in the outbox", "seconds",
            () -> stats.get().oldest().map(d -> d.toMillis() / 1000.0).orElse(0.0));
        metrics.gauge("kafka.outbox.parked", "Events in the outbox Kafka wouldn't take", "", () -> stats.get().parked());
    }
}
