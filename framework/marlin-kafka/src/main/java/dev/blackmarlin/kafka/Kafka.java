package dev.blackmarlin.kafka;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.metrics.Counter;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.metrics.MetricsSource;
import dev.blackmarlin.core.spi.DataScope;
import dev.blackmarlin.core.tx.Transactions;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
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
 * <p>Settings, under {@code marlin.kafka}: {@code bootstrap-servers} (required),
 * {@code client-id} and {@code group-id} (both default to {@code app.name}), {@code send-timeout}
 * (30s), {@code retry-backoff} (1s, doubling up to {@code retry-backoff-max}, 30s),
 * {@code create-topics} (true under the dev and test profiles), and {@code properties.*}, passed
 * to the Kafka clients as they are, for SASL and TLS.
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

    private final Map<String, Object> clientProperties;
    private final String groupId;
    private final Duration sendTimeout;
    private final Duration backoff;
    private final Duration backoffMax;
    private final boolean createTopics;
    private final EventTypes types;

    private volatile KafkaProducer<String, byte[]> producer;
    private final Set<String> knownTopics = ConcurrentHashMap.newKeySet();
    private List<Consumers.Definition<?>> definitions = List.of();
    private List<Transactions> transactions = List.of();
    private DataScope scope;
    private final List<ConsumerLoop<?>> loops = new ArrayList<>();
    private volatile boolean stopping;

    private volatile Counter published;
    private volatile Counter publishFailed;
    final Map<String, Counter> handled = new ConcurrentHashMap<>();
    private volatile Metrics metrics;

    private Kafka(Builder b) {
        this.clientProperties = Map.copyOf(b.properties);
        this.groupId = b.groupId;
        this.sendTimeout = b.sendTimeout;
        this.backoff = b.backoff;
        this.backoffMax = b.backoffMax;
        this.createTopics = b.createTopics;
        this.types = EventTypes.load(b.loader);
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
        for (Transactions tx : transactions) {
            if (tx.active()) {
                throw new IllegalStateException("events.publish(" + event.getClass().getSimpleName() + ") ran inside a"
                    + " transaction, and Kafka has no outbox, so the event would go out even if the transaction rolled back."
                    + " Publish after the transaction commits, or give Kafka an outbox in the same database (ADR 0036, phase K2).");
            }
        }
        type.validate(event);
        send(record(type, event));
    }

    private ProducerRecord<String, byte[]> record(EventType<Object> type, Object event) {
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(type.topic(), type.key(event), Json.writeBytes(event));
        String name = type.name(event);
        if (name != null) {
            record.headers().add(new RecordHeader(TYPE_HEADER, name.getBytes(StandardCharsets.UTF_8)));
        }
        String tenant = tenant();
        if (tenant != null) {
            record.headers().add(new RecordHeader(TENANT_HEADER, tenant.getBytes(StandardCharsets.UTF_8)));
        }
        return record;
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
            producer().send(record).get(sendTimeout.toMillis() + 5_000, TimeUnit.MILLISECONDS);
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
        loops.forEach(ConsumerLoop::stop);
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

    Map<String, Object> clientProperties() {
        return clientProperties;
    }

    DataScope scope() {
        return scope;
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

    // ---------------------------------------------------------------- builder

    public static final class Builder {

        private final Map<String, Object> properties = new LinkedHashMap<>();
        private String groupId;
        private Duration sendTimeout = Duration.ofSeconds(30);
        private Duration backoff = Duration.ofSeconds(1);
        private Duration backoffMax = Duration.ofSeconds(30);
        private boolean createTopics;
        private ClassLoader loader = Kafka.class.getClassLoader();

        private Builder() {
        }

        /** Reads {@code marlin.kafka.*}. */
        public Builder fromConfig(Config config) {
            String servers = config.get("marlin.kafka.bootstrap-servers").map(String::strip).filter(s -> !s.isEmpty())
                .orElseThrow(() -> new ConfigException("marlin.kafka.bootstrap-servers isn't set. Set it to the brokers, such as"
                    + " ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092} in application.yml."));
            String prefix = "marlin.kafka.properties.";
            for (String key : config.keys()) {
                if (key.startsWith(prefix)) {
                    config.get(key).ifPresent(v -> properties.put(key.substring(prefix.length()), v));
                }
            }
            properties.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, servers);
            Optional<String> app = config.get("app.name").map(String::strip).filter(s -> !s.isEmpty());
            config.get("marlin.kafka.client-id").or(() -> app).ifPresent(id -> properties.putIfAbsent("client.id", id));
            this.groupId = config.get("marlin.kafka.group-id").map(String::strip).filter(s -> !s.isEmpty()).or(() -> app).orElse(null);
            this.sendTimeout = config.getDuration("marlin.kafka.send-timeout", sendTimeout);
            this.backoff = config.getDuration("marlin.kafka.retry-backoff", backoff);
            this.backoffMax = config.getDuration("marlin.kafka.retry-backoff-max", backoffMax);
            this.createTopics = config.getBoolean("marlin.kafka.create-topics", config.hasProfile("dev") || config.hasProfile("test"));
            return this;
        }

        /** Sets a Kafka client property, such as {@code security.protocol}. */
        public Builder property(String key, Object value) {
            properties.put(key, value);
            return this;
        }

        public Builder groupId(String groupId) {
            this.groupId = groupId;
            return this;
        }

        public Builder createTopics(boolean createTopics) {
            this.createTopics = createTopics;
            return this;
        }

        /** Where to find the generated event types; the default is the framework's class loader. */
        public Builder classLoader(ClassLoader loader) {
            this.loader = loader;
            return this;
        }

        public Kafka build() {
            if (!properties.containsKey(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG)) {
                throw new ConfigException("Kafka needs bootstrap servers: call fromConfig(config) with marlin.kafka.bootstrap-servers"
                    + " set, or property(\"bootstrap.servers\", \"localhost:9092\").");
            }
            return new Kafka(this);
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
