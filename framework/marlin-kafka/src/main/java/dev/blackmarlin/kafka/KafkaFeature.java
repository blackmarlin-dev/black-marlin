package dev.blackmarlin.kafka;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.spi.DataScope;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.core.tx.Transactions;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Hands the app's {@link Consumer} methods to its {@link Kafka} (or {@link TestEvents}), with the
 * app's transactions, so publishing inside one is caught, and its data scope, so consumers run for
 * the tenant an event was published for.
 */
public final class KafkaFeature implements Feature {

    @Override
    public String name() {
        return "kafka";
    }

    @Override
    public void install(MarlinApp app) {
        List<Consumers.Definition<?>> consumers = app.container().find(Consumers.class).map(Consumers::list).orElse(List.of());
        List<Events> events = provided(app, Events.class);
        if (events.isEmpty()) {
            if (!consumers.isEmpty()) {
                Consumers.Definition<?> first = consumers.getFirst();
                throw new IllegalStateException(first.source() + " consumes " + first.type().topic() + ", but no module provides"
                    + " Events. Provide one: @Provides static Events events(Config config) { return Kafka.builder()"
                    + ".fromConfig(config).build(); }, or run marlin add kafka.");
            }
            return;
        }
        if (events.size() > 1) {
            throw new IllegalStateException("Two modules provide Events: " + events.stream().map(e -> e.getClass().getSimpleName())
                .toList() + ". Keep one, such as the KafkaModule marlin add kafka writes.");
        }
        List<DataScope> scopes = provided(app, DataScope.class);
        if (scopes.size() > 1) {
            throw new IllegalStateException("Kafka carries one DataScope with events, but " + scopes.stream()
                .map(s -> s.getClass().getSimpleName()).toList() + " are provided. Keep one Tenants provider.");
        }
        DataScope scope = scopes.isEmpty() ? null : scopes.getFirst();
        switch (events.getFirst()) {
            case Kafka kafka -> kafka.attach(consumers, provided(app, Transactions.class), scope);
            case TestEvents test -> test.attach(consumers, provided(app, Transactions.class), scope);
            default -> {
            }
        }
    }

    private static <T> List<T> provided(MarlinApp app, Class<T> type) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }
}
