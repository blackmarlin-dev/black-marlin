package dev.blackmarlin.kafka;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigChange;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.metrics.Counter;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.metrics.MetricsSource;
import dev.blackmarlin.core.spi.DataScope;
import dev.blackmarlin.core.tx.Transactions;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.InvalidRecordException;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.RecordBatchTooLargeException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Kafka for the app: publishes {@link Event}s and runs the {@link Consumer} methods. Provide it as
 * {@link Events} in a module; {@code marlin add kafka} writes this:
 *
 * <pre>{@code
 * @Provides
 * static Events events(Config config) {
 *     return Kafka.builder().fromConfig(config).build();
 * }
 * }</pre>
 *
 * <p>With an {@link Outbox}, an event published inside a transaction is written in it and sent
 * after the commit by a relay; {@code marlin add kafka} gives apps on Postgres a
 * {@link DatabaseOutbox}, and apps on MongoDB a {@link MongoOutbox}. Without one, publishing inside a transaction fails, since the event
 * would go out even if the transaction rolled back.
 *
 * <p>Settings, under {@code marlin.kafka}: {@code bootstrap-servers} (required),
 * {@code client-id} and {@code group-id} (both default to {@code app.name}), {@code send-timeout}
 * (30s), {@code retry-backoff} (1s, doubling up to {@code retry-backoff-max}, 30s),
 * {@code create-topics} (true under the dev and test profiles), and {@code properties.*}, passed
 * to the Kafka clients as they are, for SASL and TLS. A config reload can change
 * {@code properties.*}, such as rotated SASL credentials: Kafka is asked to accept them first, then
 * publishing moves to a new producer and each consumer reconnects. A change to
 * {@code bootstrap-servers} needs a restart.
 */
public final class Kafka implements Events, Lifecycle, MetricsSource {

    /** The tenant an event was published for. */
    public static final String TENANT_HEADER = "marlin-tenant";
    /** For a sealed {@link Event} interface, which record the payload is. */
    public static final String TYPE_HEADER = "marlin-type";
    /** On dead letters: why the event couldn't be handled. */
    public static final String ERROR_HEADER = "marlin-error";
    /** On dead letters: where the event was, and how often it was tried. */
    public static final String ORIGINAL_TOPIC_HEADER = "marlin-original-topic";
    public static final String ORIGINAL_PARTITION_HEADER = "marlin-original-partition";
    public static final String ORIGINAL_OFFSET_HEADER = "marlin-original-offset";
    public static final String ATTEMPTS_HEADER = "marlin-attempts";
    /** The suffix of dead-letter topics. */
    public static final String DEAD_LETTER_SUFFIX = ".dlt";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.kafka");

    private volatile Map<String, Object> clientProperties;
    /** Puts the client properties together from {@code marlin.kafka.properties.*}, for reloads. */
    private final UnaryOperator<Map<String, Object>> assemble;
    private final String groupId;
    private final Duration sendTimeout;
    private final Duration backoff;
    private final Duration backoffMax;
    private final boolean createTopics;
    private final boolean tracing;
    private final EventTypes types;
    private final Outbox outbox;

    private volatile KafkaProducer<String, byte[]> producer;
    private final Set<String> knownTopics = ConcurrentHashMap.newKeySet();
    private List<Consumers.Definition<?>> definitions = List.of();
    private List<Transactions> transactions = List.of();
    private DataScope scope;
    private volatile dev.blackmarlin.core.errors.Errors errors = new dev.blackmarlin.core.errors.Errors();
    private final List<ConsumerLoop<?>> loops = new CopyOnWriteArrayList<>();
    private volatile boolean stopping;
    private final Semaphore wake = new Semaphore(0);
    private Thread relay;

    private volatile Counter published;
    private volatile Counter publishFailed;
    final Map<String, Counter> handled = new ConcurrentHashMap<>();
    private volatile Metrics metrics;

    /** Whether consumers continue the trace an event carries ({@code marlin.tracing.enabled}). */
    boolean tracing() {
        return tracing;
    }

    private Kafka(Builder b) {
        this.assemble = b::assemble;
        this.clientProperties = Map.copyOf(b.assemble(b.configured));
        this.groupId = b.groupId;
        this.sendTimeout = b.sendTimeout;
        this.backoff = b.backoff;
        this.backoffMax = b.backoffMax;
        this.createTopics = b.createTopics;
        this.tracing = b.tracing;
        this.types = EventTypes.load(b.loader);
        this.outbox = b.outbox;
    }

    public static Builder builder() {
        return new Builder();
    }

    // ---------------------------------------------------------------- publishing

    @Override
    public void publish(Object event) {
        if (event == null) {
            throw new IllegalArgumentException("events.publish(null): pass an @Event record.");
        }
        EventType<Object> type = types.of(event.getClass());
        type.validate(event);
        if (outbox != null && outbox.inTransaction()) {
            outbox.add(new Outbox.NewEvent(type.topic(), type.key(event), headers(type, event), Json.writeBytes(event), Instant.now()));
            outbox.afterCommit(this::wakeRelay);
            return;
        }
        for (Transactions tx : transactions) {
            if (tx.active()) {
                throw new IllegalStateException("events.publish(" + event.getClass().getSimpleName() + ") ran inside a transaction"
                    + (outbox == null
                        ? ", and Kafka has no outbox, so the event would go out even if the transaction rolled back. Give Kafka"
                            + " an outbox in the same database in KafkaModule: .outbox(new DatabaseOutbox(db)) with the"
                            + " marlin_outbox migration on Postgres, or .outbox(new MongoOutbox(mongo)) on MongoDB (marlin add"
                            + " kafka writes either), or publish after the commit."
                        : " the outbox can't write in, so the event would go out even if the transaction rolled back. Build"
                            + " the outbox on the Db or Mongo the transaction uses, or publish after the commit."));
            }
        }
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(type.topic(), type.key(event), Json.writeBytes(event));
        headers(type, event).forEach((k, v) -> record.headers().add(new RecordHeader(k, v.getBytes(StandardCharsets.UTF_8))));
        send(record);
    }

    /** The headers an event carries: which record it is, for sealed events, the tenant and the trace. */
    private Map<String, String> headers(EventType<Object> type, Object event) {
        Map<String, String> headers = new LinkedHashMap<>();
        String name = type.name(event);
        if (name != null) {
            headers.put(TYPE_HEADER, name);
        }
        String tenant = tenant();
        if (tenant != null) {
            headers.put(TENANT_HEADER, tenant);
        }
        if (tracing) {
            TraceContext.current().ifPresent(trace -> {
                headers.put(TraceContext.TRACEPARENT, trace.traceparent());
                if (trace.traceState() != null) {
                    headers.put(TraceContext.TRACESTATE, trace.traceState());
                }
            });
        }
        return headers;
    }

    /** The current tenant, from the app's {@link DataScope}, when the work is for one. */
    private String tenant() {
        String s = scope == null ? null : scope.dataScope();
        return s != null && s.startsWith("tenant:") ? s.substring("tenant:".length()) : null;
    }

    /** Sends and waits for Kafka's acknowledgement. */
    void send(ProducerRecord<String, byte[]> record) {
        ensureTopic(record.topic());
        try {
            sendAsync(record).get(sendTimeout.toMillis() + 5_000, TimeUnit.MILLISECONDS);
            count(published);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            count(publishFailed);
            throw new EventPublishException("Interrupted while sending to " + record.topic() + ".", e);
        } catch (ExecutionException | TimeoutException e) {
            count(publishFailed);
            Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
            throw new EventPublishException("Kafka didn't take the event for " + record.topic() + " within " + sendTimeout.toSeconds()
                + "s: " + cause.getMessage() + ". Check that marlin.kafka.bootstrap-servers ("
                + clientProperties.get(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG) + ") reaches a broker and that the topic exists.",
                cause);
        }
    }

    /** Hands the record to the producer; one swapped out by a config reload passes it to the new one. */
    private Future<RecordMetadata> sendAsync(ProducerRecord<String, byte[]> record) {
        KafkaProducer<String, byte[]> p = producer();
        try {
            return p.send(record);
        } catch (IllegalStateException closed) {
            if (p == producer) {
                throw closed;
            }
            return producer().send(record);
        }
    }

    private KafkaProducer<String, byte[]> producer() {
        KafkaProducer<String, byte[]> p = producer;
        if (p == null) {
            synchronized (this) {
                p = producer;
                if (p == null) {
                    Map<String, Object> props = new HashMap<>(clientProperties);
                    props.putIfAbsent(ProducerConfig.ACKS_CONFIG, "all");
                    props.putIfAbsent(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
                    long timeout = sendTimeout.toMillis();
                    props.putIfAbsent(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, (int) timeout);
                    props.putIfAbsent(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) Math.max(1_000, Math.min(15_000, timeout - 100)));
                    props.putIfAbsent(ProducerConfig.LINGER_MS_CONFIG, 5);
                    props.putIfAbsent(ProducerConfig.MAX_BLOCK_MS_CONFIG, timeout);
                    producer = p = new KafkaProducer<>(props, new StringSerializer(), new ByteArraySerializer());
                }
            }
        }
        return p;
    }

    // ---------------------------------------------------------------- topics

    /** Under {@code create-topics}, makes a topic before its first use; otherwise does nothing. */
    private void ensureTopic(String topic) {
        if (!createTopics || knownTopics.contains(topic)) {
            return;
        }
        ensureTopics(Set.of(topic));
    }

    /**
     * Makes sure topics exist: creates the missing ones under {@code create-topics}, or fails naming
     * them. Called at startup for the topics consumers read and write dead letters to.
     */
    void ensureTopics(Set<String> topics) {
        Set<String> wanted = new LinkedHashSet<>(topics);
        wanted.removeAll(knownTopics);
        if (wanted.isEmpty()) {
            return;
        }
        Map<String, Object> props = new HashMap<>(clientProperties);
        props.putIfAbsent("request.timeout.ms", (int) Math.min(15_000, sendTimeout.toMillis()));
        props.putIfAbsent("default.api.timeout.ms", (int) sendTimeout.toMillis());
        try (Admin admin = Admin.create(props)) {
            Set<String> existing = admin.listTopics().names().get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
            Set<String> missing = new LinkedHashSet<>(wanted);
            missing.removeAll(existing);
            if (!missing.isEmpty()) {
                if (!createTopics) {
                    throw new IllegalStateException("Kafka has no topic " + String.join(", ", missing) + ". Create "
                        + (missing.size() == 1 ? "it" : "them") + " with the partitions and retention production needs (the"
                        + " .dlt topics hold events consumers gave up on), or set marlin.kafka.create-topics: true to have the app"
                        + " create them with the broker's defaults.");
                }
                List<NewTopic> create = missing.stream().map(t -> new NewTopic(t, Optional.empty(), Optional.empty())).toList();
                try {
                    admin.createTopics(create).all().get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
                    LOG.log(System.Logger.Level.INFO, "Created Kafka topics " + String.join(", ", missing));
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof TopicExistsException)) {
                        throw e;
                    }
                }
            }
            knownTopics.addAll(wanted);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while checking Kafka topics.", e);
        } catch (ExecutionException | TimeoutException e) {
            Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
            throw new IllegalStateException("Couldn't reach Kafka at " + clientProperties.get(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG)
                + " to check topics " + String.join(", ", wanted) + ": " + cause.getMessage() + ". Start Kafka, or point"
                + " marlin.kafka.bootstrap-servers at it.", cause);
        }
    }

    // ---------------------------------------------------------------- the outbox relay

    /** {@code message} without its full stop, so a sentence can go on after it. */
    static String withoutFinalStop(String message) {
        if (message == null) {
            return "no details";
        }
        String trimmed = message.strip();
        while (trimmed.endsWith(".")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /** The most events the relay sends in one batch. */
    static final int RELAY_BATCH = 500;
    /** How long the relay waits for a commit to wake it before looking anyway, for other instances' events. */
    static final Duration RELAY_POLL = Duration.ofMillis(500);

    private void wakeRelay() {
        if (wake.availablePermits() == 0) {
            wake.release();
        }
    }

    private void startRelay() {
        relay = Thread.ofVirtual().name("marlin-outbox-relay").start(this::relayLoop);
    }

    /**
     * Sends the outbox's events until the app stops: batch after batch while there are some,
     * then waits for a commit or the poll interval. After a failure Kafka may recover from, waits
     * {@code retry-backoff}, doubling, before trying the same events again, so their order holds.
     */
    private void relayLoop() {
        int failures = 0;
        int readFailures = 0;
        long lastReadWarning = 0;
        while (!stopping) {
            boolean full = false;
            boolean failed;
            try {
                RelayResult result = new RelayResult();
                int n = outbox.relay(RELAY_BATCH, batch -> deliver(batch, result));
                full = n == RELAY_BATCH;
                failed = result.failed;
                if (readFailures > 0) {
                    LOG.log(System.Logger.Level.INFO, "The outbox relay reads the outbox again, after " + readFailures
                        + (readFailures == 1 ? " failed attempt." : " failed attempts."));
                    readFailures = 0;
                }
            } catch (RuntimeException e) {
                if (stopping) {
                    return;
                }
                // The first failure in a row shows its stack trace; while the database stays
                // unreachable, such as when a laptop sleeps, one line a minute says it's still trying.
                readFailures++;
                long now = System.nanoTime();
                String reason = withoutFinalStop(e.getMessage());
                if (readFailures == 1) {
                    lastReadWarning = now;
                    LOG.log(System.Logger.Level.WARNING, "The outbox relay couldn't read the outbox: " + reason
                        + ". It tries again; check the database.", e);
                } else if (now - lastReadWarning >= TimeUnit.MINUTES.toNanos(1)) {
                    lastReadWarning = now;
                    LOG.log(System.Logger.Level.WARNING, "The outbox relay still can't read the outbox (" + readFailures
                        + " attempts): " + reason + ". It keeps trying; check the database.");
                }
                failed = true;
            }
            failures = failed ? failures + 1 : 0;
            try {
                if (failed) {
                    if (wait(backoff(failures + 1))) {
                        return;
                    }
                } else if (!full) {
                    wake.tryAcquire(RELAY_POLL.toMillis(), TimeUnit.MILLISECONDS);
                    wake.drainPermits();
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Waits, or less if the app stops; true when it's stopping. */
    private boolean wait(Duration d) throws InterruptedException {
        long until = System.nanoTime() + d.toNanos();
        while (!stopping) {
            long left = until - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            Thread.sleep(Math.min(TimeUnit.NANOSECONDS.toMillis(left) + 1, 200));
        }
        return true;
    }

    private static final class RelayResult {
        boolean failed;
    }

    /**
     * Sends a batch in order and waits for every acknowledgement. Events Kafka won't ever take
     * (too large, a bad topic, no authorization) are parked so the rest go on; the others are
     * kept to try again.
     */
    private Outbox.Delivery deliver(List<Outbox.Entry> batch, RelayResult result) {
        Set<Long> sent = new LinkedHashSet<>();
        Map<Long, String> parked = new LinkedHashMap<>();
        Map<Long, String> failed = new LinkedHashMap<>();
        try {
            ensureTopics(batch.stream().map(Outbox.Entry::topic).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new)));
        } catch (RuntimeException e) {
            result.failed = true;
            LOG.log(System.Logger.Level.WARNING, "The outbox relay couldn't send " + batch.size() + " events: " + e.getMessage());
            batch.forEach(entry -> failed.put(entry.id(), e.getMessage()));
            return new Outbox.Delivery(sent, parked, failed);
        }
        List<Future<RecordMetadata>> acks = new ArrayList<>(batch.size());
        for (Outbox.Entry entry : batch) {
            ProducerRecord<String, byte[]> record = new ProducerRecord<>(entry.topic(), entry.key(), entry.payload());
            entry.headers().forEach((k, v) -> record.headers().add(new RecordHeader(k, v.getBytes(StandardCharsets.UTF_8))));
            try {
                acks.add(sendAsync(record));
            } catch (RuntimeException e) {
                acks.add(java.util.concurrent.CompletableFuture.failedFuture(e));
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sendTimeout.toMillis() + 5_000);
        for (int i = 0; i < batch.size(); i++) {
            Outbox.Entry entry = batch.get(i);
            try {
                acks.get(i).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                sent.add(entry.id());
                count(published);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                result.failed = true;
                failed.put(entry.id(), "interrupted");
            } catch (ExecutionException | TimeoutException e) {
                Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                String message = cause.getMessage() == null ? "" : cause.getMessage().strip().replaceAll("\\.+$", "");
                String error = cause.getClass().getSimpleName() + ": " + message;
                count(publishFailed);
                if (parks(cause)) {
                    parked.put(entry.id(), error);
                    LOG.log(System.Logger.Level.ERROR, "Kafka won't take outbox event " + entry.id() + " for " + entry.topic()
                        + ", so it's parked: " + error + ". Fix the cause, then retry it (" + outbox.getClass().getSimpleName() + ".retry(" + entry.id()
                        + ")) or remove it.");
                } else {
                    result.failed = true;
                    failed.put(entry.id(), error);
                }
            }
        }
        if (result.failed) {
            LOG.log(System.Logger.Level.WARNING, "Kafka didn't take " + failed.size() + " of " + batch.size() + " outbox events ("
                + failed.values().iterator().next() + "). The relay tries them again; check that marlin.kafka.bootstrap-servers ("
                + clientProperties.get(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG) + ") reaches a broker.");
        }
        return new Outbox.Delivery(sent, parked, failed);
    }

    /** Whether Kafka will never take the event as it is, so retrying would only hold up the rest. */
    static boolean parks(Throwable error) {
        return error instanceof RecordTooLargeException
            || error instanceof RecordBatchTooLargeException
            || error instanceof InvalidTopicException
            || error instanceof InvalidRecordException
            || error instanceof AuthorizationException
            || error instanceof SerializationException;
    }

    // ---------------------------------------------------------------- consumers

    /**
     * Takes the app's consumer methods, its transactions and its data scope. Called by
     * marlin-kafka's feature before the app starts.
     */
    public void attach(List<Consumers.Definition<?>> consumers, List<Transactions> transactions, DataScope scope) {
        this.definitions = List.copyOf(consumers);
        this.transactions = List.copyOf(transactions);
        this.scope = scope;
        Map<String, String> seen = new HashMap<>();
        for (Consumers.Definition<?> d : definitions) {
            String group = group(d);
            String other = seen.putIfAbsent(d.type().topic() + "|" + group, d.source());
            if (other != null) {
                throw new IllegalStateException(d.source() + " and " + other + " both consume " + d.type().topic() + " in group "
                    + group + ", so each would get only some of the events. Give one its own group = \"...\".");
            }
        }
    }

    /** The consumers' group: their own, or {@code marlin.kafka.group-id}. */
    String group(Consumers.Definition<?> d) {
        if (!d.group().isEmpty()) {
            return d.group();
        }
        if (groupId == null) {
            throw new ConfigException(d.source() + " consumes " + d.type().topic() + " in the app's consumer group, but neither"
                + " marlin.kafka.group-id nor app.name is set. Set app.name (marlin new does), or marlin.kafka.group-id.");
        }
        return groupId;
    }

    @Override
    public void onStart() {
        if (outbox != null) {
            startRelay();
        }
        List<Consumers.Definition<?>> running = definitions.stream().filter(d -> d.concurrency() > 0).toList();
        if (running.isEmpty()) {
            return;
        }
        Set<String> topics = new LinkedHashSet<>();
        for (Consumers.Definition<?> d : running) {
            topics.add(d.type().topic());
            topics.add(d.type().topic() + DEAD_LETTER_SUFFIX);
        }
        ensureTopics(topics);
        for (Consumers.Definition<?> d : running) {
            for (int i = 0; i < d.concurrency(); i++) {
                ConsumerLoop<?> loop = new ConsumerLoop<>(this, d, group(d), i);
                loops.add(loop);
                loop.start();
            }
        }
    }

    @Override
    public void onStop() {
        stopping = true;
        wakeRelay();
        loops.forEach(ConsumerLoop::stop);
        if (relay != null) {
            try {
                relay.join(Duration.ofSeconds(30));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (ConsumerLoop<?> loop : loops) {
            loop.join(Duration.ofSeconds(30));
        }
        loops.clear();
        KafkaProducer<String, byte[]> p = producer;
        if (p != null) {
            p.close(Duration.ofSeconds(10));
        }
    }

    boolean stopping() {
        return stopping;
    }

    /**
     * Takes new {@code marlin.kafka.properties.*}: a reload first connects with them and fails
     * without changing anything if Kafka refuses. Then publishing uses a new producer (the old one
     * finishes what it was sending) and each consumer reconnects, going on from its last committed
     * offset.
     */
    private ConfigChange rotation() {
        return new ConfigChange() {
            @Override
            public void check(Config fresh) {
                Map<String, Object> next = next(fresh);
                if (next.equals(clientProperties)) {
                    return;
                }
                Map<String, Object> props = new HashMap<>(next);
                int timeout = (int) Math.min(10_000, sendTimeout.toMillis());
                props.put("request.timeout.ms", timeout);
                props.put("default.api.timeout.ms", timeout);
                Admin admin;
                try {
                    admin = Admin.create(props);
                } catch (RuntimeException e) {
                    throw new ConfigException("they aren't settings the Kafka client takes (" + message(e) + "). Fix"
                        + " marlin.kafka.properties; the app keeps the old ones.");
                }
                try {
                    admin.describeCluster().nodes().get(timeout + 1_000L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ConfigException("interrupted while trying them on Kafka.");
                } catch (ExecutionException | TimeoutException e) {
                    throw new ConfigException("Kafka at " + next.get(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG)
                        + (e instanceof ExecutionException ? " refused them (" + message(e.getCause()) + ")"
                            : " didn't answer within " + timeout / 1000 + "s")
                        + ". Give the Kafka user the new credentials first (for SCRAM, kafka-configs --alter --add-config),"
                        + " then change marlin.kafka.properties.");
                } finally {
                    admin.close(Duration.ofSeconds(2));
                }
            }

            @Override
            public void apply(Config fresh) {
                Map<String, Object> next = next(fresh);
                if (next.equals(clientProperties)) {
                    return;
                }
                KafkaProducer<String, byte[]> old;
                synchronized (Kafka.this) {
                    clientProperties = next;
                    old = producer;
                    producer = null;
                }
                if (old != null) {
                    Thread.ofVirtual().name("marlin-kafka-producer-close").start(() -> old.close(Duration.ofSeconds(30)));
                }
                loops.forEach(ConsumerLoop::reconnect);
                LOG.log(System.Logger.Level.INFO, "Kafka settings changed: publishing uses a new producer and "
                    + loops.size() + " consumer(s) reconnect with them.");
            }

            private Map<String, Object> next(Config fresh) {
                return Map.copyOf(assemble.apply(Builder.configured(fresh)));
            }
        };
    }

    private static String message(Throwable e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m.replaceAll("\\.+$", "");
    }

    Map<String, Object> clientProperties() {
        return clientProperties;
    }

    DataScope scope() {
        return scope;
    }

    /**
     * Uses the app's error rules (ADR 0051): a consumer that throws a {@code @NotRetryable}
     * exception sends the event to the dead-letter topic at once. marlin-kafka's feature calls
     * this when the app starts.
     *
     * @param errors the app's error rules
     */
    public void errors(dev.blackmarlin.core.errors.Errors errors) {
        this.errors = errors;
    }

    /** Whether a consumer that threw {@code error} gets its remaining attempts. */
    boolean retryable(Throwable error) {
        return errors.retryable(error);
    }

    /** The wait before retry {@code attempt} (2 for the first retry): doubling from {@code retry-backoff}. */
    Duration backoff(int attempt) {
        long ms = backoff.toMillis() << Math.min(20, Math.max(0, attempt - 2));
        return Duration.ofMillis(Math.min(ms, backoffMax.toMillis()));
    }

    /** Counts an event a consumer handled: {@code result} is handled, retried or dead-lettered. */
    void countHandled(String topic, String result) {
        Metrics m = metrics;
        if (m != null) {
            count(handled.computeIfAbsent(topic + "|" + result,
                k -> m.counter("kafka.consumed", "Events consumers handled, by topic and result", "topic", topic, "result", result)));
        }
    }

    private static void count(Counter counter) {
        if (counter != null) {
            counter.increment();
        }
    }

    @Override
    public void registerMetrics(Metrics metrics) {
        this.metrics = metrics;
        this.published = metrics.counter("kafka.published", "Events Kafka acknowledged");
        this.publishFailed = metrics.counter("kafka.publish.failed", "Events Kafka didn't take");
    }

    /** The {@code @Event} types found on the class path. */
    EventTypes types() {
        return types;
    }

    /** The outbox, or null. */
    Outbox outbox() {
        return outbox;
    }

    /** The app's consumer methods. */
    List<Consumers.Definition<?>> definitions() {
        return definitions;
    }

    // ---------------------------------------------------------------- builder

    public static final class Builder {

        /** The properties from {@code marlin.kafka.properties.*}. */
        private Map<String, Object> configured = new LinkedHashMap<>();
        /** The ones set with {@link #property}, which win. */
        private final Map<String, Object> code = new LinkedHashMap<>();
        private String servers;
        private String clientId;
        private Config config;
        private String groupId;
        private Duration sendTimeout = Duration.ofSeconds(30);
        private Duration backoff = Duration.ofSeconds(1);
        private Duration backoffMax = Duration.ofSeconds(30);
        private boolean createTopics;
        private boolean tracing = true;
        private ClassLoader loader = Kafka.class.getClassLoader();
        private Outbox outbox;

        private Builder() {
        }

        /** Reads {@code marlin.kafka.*}. */
        public Builder fromConfig(Config config) {
            String servers = config.get("marlin.kafka.bootstrap-servers").map(String::strip).filter(s -> !s.isEmpty())
                .orElseThrow(() -> new ConfigException("marlin.kafka.bootstrap-servers isn't set. Set it to the brokers, such as"
                    + " ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092} in application.yml."));
            this.config = config;
            this.configured = configured(config);
            this.servers = servers;
            Optional<String> app = config.get("app.name").map(String::strip).filter(s -> !s.isEmpty());
            this.clientId = config.get("marlin.kafka.client-id").or(() -> app).orElse(null);
            this.groupId = config.get("marlin.kafka.group-id").map(String::strip).filter(s -> !s.isEmpty()).or(() -> app).orElse(null);
            this.sendTimeout = config.getDuration("marlin.kafka.send-timeout", sendTimeout);
            this.backoff = config.getDuration("marlin.kafka.retry-backoff", backoff);
            this.backoffMax = config.getDuration("marlin.kafka.retry-backoff-max", backoffMax);
            this.createTopics = config.getBoolean("marlin.kafka.create-topics", config.hasProfile("dev") || config.hasProfile("test"));
            this.tracing = config.getBoolean(TraceContext.ENABLED, true);
            return this;
        }

        /** Sets a Kafka client property, such as {@code security.protocol}. */
        public Builder property(String key, Object value) {
            code.put(key, value);
            return this;
        }

        /** {@code marlin.kafka.properties.*}, without the prefix. */
        static Map<String, Object> configured(Config config) {
            String prefix = "marlin.kafka.properties.";
            Map<String, Object> out = new LinkedHashMap<>();
            for (String key : config.keys()) {
                if (key.startsWith(prefix)) {
                    config.get(key).ifPresent(v -> out.put(key.substring(prefix.length()), v));
                }
            }
            return out;
        }

        /** The client properties: the configured ones, the brokers and client id, then those set in code. */
        private Map<String, Object> assemble(Map<String, Object> configured) {
            Map<String, Object> out = new LinkedHashMap<>(configured);
            if (servers != null) {
                out.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, servers);
            }
            if (clientId != null) {
                out.putIfAbsent("client.id", clientId);
            }
            out.putAll(code);
            return out;
        }

        public Builder groupId(String groupId) {
            this.groupId = groupId;
            return this;
        }

        public Builder createTopics(boolean createTopics) {
            this.createTopics = createTopics;
            return this;
        }

        /**
         * Where events published inside a transaction wait until it commits, such as
         * {@code new DatabaseOutbox(db)} on the Db the app's transactions use, or
         * {@code new MongoOutbox(mongo)} on its Mongo.
         */
        public Builder outbox(Outbox outbox) {
            this.outbox = outbox;
            return this;
        }

        /** Where to find the generated event types; the default is the framework's class loader. */
        public Builder classLoader(ClassLoader loader) {
            this.loader = loader;
            return this;
        }

        public Kafka build() {
            if (!assemble(configured).containsKey(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG)) {
                throw new ConfigException("Kafka needs bootstrap servers: call fromConfig(config) with marlin.kafka.bootstrap-servers"
                    + " set, or property(\"bootstrap.servers\", \"localhost:9092\").");
            }
            Kafka kafka = new Kafka(this);
            if (config != null) {
                config.watch(List.of("marlin.kafka.properties.*"), kafka.rotation());
            }
            return kafka;
        }
    }

    /** The generated {@link EventType}s, by the record classes they cover. */
    static final class EventTypes {

        private final Map<Class<?>, EventType<?>> byClass;

        private EventTypes(Map<Class<?>, EventType<?>> byClass) {
            this.byClass = byClass;
        }

        static EventTypes load(ClassLoader loader) {
            Map<Class<?>, EventType<?>> map = new HashMap<>();
            for (EventType<?> type : ServiceLoader.load(EventType.class, loader)) {
                map.putIfAbsent(type.type(), type);
                for (Class<?> c : type.classes()) {
                    map.putIfAbsent(c, type);
                }
            }
            return new EventTypes(map);
        }

        /** Each event type once, by topic. */
        List<EventType<?>> all() {
            Map<String, EventType<?>> byTopic = new java.util.TreeMap<>();
            byClass.values().forEach(t -> byTopic.putIfAbsent(t.topic(), t));
            return List.copyOf(byTopic.values());
        }

        @SuppressWarnings("unchecked")
        EventType<Object> of(Class<?> c) {
            EventType<?> type = byClass.get(c);
            if (type == null) {
                throw new IllegalArgumentException(c.getName() + " isn't an event: events.publish takes records with @Event(\"topic\")."
                    + " Add @Event to " + c.getSimpleName() + ", or to a sealed interface it implements, and rebuild.");
            }
            return (EventType<Object>) type;
        }
    }
}
