package dev.blackmarlin.kafka;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Route;
import dev.blackmarlin.core.spi.DataScope;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.core.tx.Transactions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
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
        List<Consumers.Definition<?>> consumers = withGlobalInterceptors(
            app.container().find(Consumers.class).map(Consumers::list).orElse(List.of()),
            app.interceptors(dev.blackmarlin.core.http.Invocation.Type.EVENT));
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
        // Tenants (marlin-data) and MongoTenants (marlin-mongo) can both be present: events carry both.
        DataScope scope = DataScope.combine(provided(app, DataScope.class));
        switch (events.getFirst()) {
            case Kafka kafka -> {
                kafka.errors(app.errors());
                kafka.attach(consumers, provided(app, Transactions.class), scope);
            }
            case TestEvents test -> test.attach(consumers, provided(app, Transactions.class), scope);
            default -> {
            }
        }
        if (app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            devUi(app, events.getFirst());
        }
    }

    /** A class's name for the Dev UI; a lambda by the class it's written in. */
    static String name(Class<?> type) {
        String name = type.getName();
        int lambda = name.indexOf("$$Lambda");
        return lambda < 0 ? name : name.substring(0, lambda) + " (lambda)";
    }

    /** Each consumer with the app's event interceptors in front of its own (ADR 0050). */
    static List<Consumers.Definition<?>> withGlobalInterceptors(List<Consumers.Definition<?>> consumers,
                                                                List<dev.blackmarlin.core.http.Interceptor> global) {
        if (global.isEmpty()) {
            return consumers;
        }
        List<Consumers.Definition<?>> out = new ArrayList<>(consumers.size());
        for (Consumers.Definition<?> d : consumers) {
            List<dev.blackmarlin.core.http.Interceptor> chain = new ArrayList<>(global);
            chain.addAll(d.interceptors());
            out.add(d.withInterceptors(chain));
        }
        return out;
    }

    /** The Dev UI's Events section: topics, consumer lag, the outbox and dead letters. */
    private static void devUi(MarlinApp app, Events events) {
        Kafka kafka = events instanceof Kafka k ? k : null;
        app.internalRoute(HttpMethod.GET, "/_marlin/api/events", ctx -> {
            Kafka.EventTypes types = kafka != null ? kafka.types() : events instanceof TestEvents t ? t.types() : null;
            List<Consumers.Definition<?>> consumers = kafka != null ? kafka.definitions()
                : events instanceof TestEvents t ? t.consumers() : List.of();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("mode", kafka != null ? "kafka" : events instanceof TestEvents ? "test" : events.getClass().getSimpleName());
            body.put("brokers", kafka == null ? null : kafka.clientProperties().get("bootstrap.servers"));
            body.put("asyncapi", app.routes().stream().filter(r -> "marlin-openapi#asyncapi".equals(r.source())).map(Route::path)
                .findFirst().orElse(null));

            Map<String, Long> lag = Map.of();
            String lagError = null;
            if (kafka != null) {
                Map<String, Set<String>> topicsByGroup = new TreeMap<>();
                consumers.forEach(d -> topicsByGroup.computeIfAbsent(kafka.group(d), g -> new java.util.TreeSet<>()).add(d.type().topic()));
                try {
                    lag = new KafkaInspector(kafka.clientProperties()).lag(topicsByGroup);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    lagError = "interrupted";
                } catch (Exception e) {
                    lagError = KafkaInspector.reason(e);
                }
            }
            List<Map<String, Object>> topics = new ArrayList<>();
            for (EventType<?> type : types == null ? List.<EventType<?>>of() : types.all()) {
                Map<String, Object> topic = new LinkedHashMap<>();
                topic.put("topic", type.topic());
                topic.put("type", type.type().getName());
                topic.put("records", type.classes().stream().map(Class::getSimpleName).toList());
                List<Map<String, Object>> readers = new ArrayList<>();
                for (Consumers.Definition<?> d : consumers) {
                    if (!d.type().topic().equals(type.topic())) {
                        continue;
                    }
                    Map<String, Object> reader = new LinkedHashMap<>();
                    String group = kafka != null ? kafka.group(d) : d.group().isEmpty() ? null : d.group();
                    reader.put("source", d.source());
                    reader.put("group", group);
                    reader.put("concurrency", d.concurrency());
                    reader.put("attempts", d.attempts());
                    reader.put("interceptors", d.interceptors().stream().map(i -> name(i.getClass())).toList());
                    reader.put("lag", group == null ? null : lag.get(group + "|" + type.topic()));
                    readers.add(reader);
                }
                topic.put("consumers", readers);
                topics.add(topic);
            }
            body.put("topics", topics);
            body.put("lagError", lagError);
            Outbox outbox = kafka == null ? null : kafka.outbox();
            if (outbox != null) {
                Outbox.Stats stats = outbox.stats();
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("store", outbox.getClass().getSimpleName());
                o.put("waiting", stats.waiting());
                o.put("oldestSeconds", stats.oldest().map(java.time.Duration::toSeconds).orElse(null));
                o.put("parked", stats.parked());
                body.put("outbox", o);
            } else {
                body.put("outbox", null);
            }
            ctx.json(body);
        }, "marlin-kafka#events");
        if (kafka == null) {
            return;
        }
        app.internalRoute(HttpMethod.GET, "/_marlin/api/events/parked", ctx -> {
            Outbox outbox = outbox(kafka);
            int limit = Math.clamp(ctx.query("limit").map(Integer::parseInt).orElse(50), 1, 200);
            ctx.json(outbox.parked(limit).stream().map(e -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", e.id());
                row.put("topic", e.topic());
                row.put("key", e.key());
                row.put("addedAt", e.addedAt() == null ? null : e.addedAt().toString());
                row.put("parkedAt", e.parkedAt() == null ? null : e.parkedAt().toString());
                row.put("attempts", e.attempts());
                row.put("error", e.error());
                row.put("headers", e.headers());
                row.put("payload", KafkaInspector.preview(e.payload()));
                return row;
            }).toList());
        }, "marlin-kafka#parked");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/events/retry", ctx -> {
            devHeader(ctx);
            long id = id(ctx);
            if (!outbox(kafka).retry(id)) {
                throw HttpStatusException.notFound("The outbox has no parked event " + id + ".");
            }
            ctx.status(202).json(Map.of("retried", id));
        }, "marlin-kafka#retry");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/events/remove", ctx -> {
            devHeader(ctx);
            long id = id(ctx);
            if (!outbox(kafka).remove(id)) {
                throw HttpStatusException.notFound("The outbox has no parked event " + id + ".");
            }
            ctx.json(Map.of("removed", id));
        }, "marlin-kafka#remove");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/events/dead-letters", ctx -> {
            String topic = ctx.query("topic").orElseThrow(() -> HttpStatusException.badRequest("Name the topic: ?topic=..."));
            if (kafka.types().all().stream().noneMatch(t -> t.topic().equals(topic))) {
                throw HttpStatusException.notFound("The app has no event on topic " + topic + ".");
            }
            int limit = Math.clamp(ctx.query("limit").map(Integer::parseInt).orElse(20), 1, 100);
            List<KafkaInspector.DeadLetter> letters;
            try {
                letters = new KafkaInspector(kafka.clientProperties()).deadLetters(topic, limit);
            } catch (RuntimeException e) {
                throw new HttpStatusException(502, "Couldn't read " + topic + Kafka.DEAD_LETTER_SUFFIX + ": " + KafkaInspector.reason(e)
                    + ". Check that Kafka is running at " + kafka.clientProperties().get("bootstrap.servers") + ".");
            }
            ctx.json(Map.of("topic", topic + Kafka.DEAD_LETTER_SUFFIX, "letters", letters.stream().map(l -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("partition", l.partition());
                row.put("offset", l.offset());
                row.put("key", l.key());
                row.put("at", l.at().toString());
                row.put("error", l.error());
                row.put("consumer", l.consumer());
                row.put("attempts", l.attempts());
                row.put("originalOffset", l.originalOffset());
                row.put("payload", l.payload());
                return row;
            }).toList()));
        }, "marlin-kafka#dead-letters");
    }

    private static Outbox outbox(Kafka kafka) {
        Outbox outbox = kafka.outbox();
        if (outbox == null) {
            throw HttpStatusException.notFound("Kafka has no outbox. Give it one in KafkaModule: .outbox(new DatabaseOutbox(db)) on Postgres, or .outbox(new MongoOutbox(mongo)) on MongoDB.");
        }
        return outbox;
    }

    private static long id(Context ctx) {
        String text = ctx.query("id").orElseThrow(() -> HttpStatusException.badRequest("Name the event: ?id=..."));
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw HttpStatusException.badRequest("id is the outbox row's number, not " + text + ".");
        }
    }

    /** Actions need the header the Dev UI sends, so a cross-site form can't trigger them. */
    private static void devHeader(Context ctx) {
        if (ctx.header("X-Marlin-Dev").isEmpty()) {
            throw new HttpStatusException(403, "Send the X-Marlin-Dev header; the Dev UI does.");
        }
    }

    private static <T> List<T> provided(MarlinApp app, Class<T> type) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }
}
