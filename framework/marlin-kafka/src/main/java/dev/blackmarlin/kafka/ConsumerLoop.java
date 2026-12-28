package dev.blackmarlin.kafka;

import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.core.spi.DataScope;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * One consumer of a {@link Consumer} method, on its own virtual thread with its own
 * {@link KafkaConsumer}. Records of a partition are handled in order; the offset is committed
 * once the method returns. A failure seeks back to the record and pauses its partition for the
 * backoff, so polling goes on and the group keeps this consumer; after the last attempt the
 * record goes to the dead-letter topic. After a config reload changes the client settings, it
 * closes its consumer and opens a new one, which goes on from the last committed offset.
 */
final class ConsumerLoop<T> {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.kafka");
    private static final Duration POLL = Duration.ofMillis(500);

    private final Kafka kafka;
    private final Consumers.Definition<T> definition;
    private final String group;
    private final String name;
    private final int index;
    private volatile KafkaConsumer<String, byte[]> consumer;
    /** Tries so far of the record a partition is retrying: partition → (offset, attempts). */
    private final Map<TopicPartition, long[]> tries = new HashMap<>();
    private final Map<TopicPartition, Long> resumeAt = new HashMap<>();
    private volatile Thread thread;
    private volatile boolean running = true;
    private volatile boolean reconnect;

    ConsumerLoop(Kafka kafka, Consumers.Definition<T> definition, String group, int index) {
        this.kafka = kafka;
        this.definition = definition;
        this.group = group;
        this.index = index;
        this.name = "marlin-kafka-" + definition.type().topic() + "-" + index;
        this.consumer = open();
    }

    /** A consumer with the current client settings. */
    private KafkaConsumer<String, byte[]> open() {
        Map<String, Object> props = new HashMap<>(kafka.clientProperties());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.putIfAbsent(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        Object clientId = props.get(ConsumerConfig.CLIENT_ID_CONFIG);
        props.put(ConsumerConfig.CLIENT_ID_CONFIG, (clientId == null ? "marlin" : clientId) + "-" + definition.type().topic() + "-" + index);
        return new KafkaConsumer<>(props, new StringDeserializer(), new ByteArrayDeserializer());
    }

    void start() {
        thread = Thread.ofVirtual().name(name).start(this::run);
    }

    void stop() {
        running = false;
        wakeup();
    }

    /** Closes the consumer and opens a new one with the current client settings. */
    void reconnect() {
        reconnect = true;
        wakeup();
    }

    private void wakeup() {
        try {
            consumer.wakeup();
        } catch (RuntimeException closed) {
            // Between consumers; the loop sees the flag before it polls again.
        }
    }

    void join(Duration timeout) {
        Thread t = thread;
        if (t == null) {
            return;
        }
        try {
            if (!t.join(timeout)) {
                LOG.log(System.Logger.Level.WARNING, name + " didn't stop within " + timeout.toSeconds() + "s; interrupting it.");
                t.interrupt();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        KafkaConsumer<String, byte[]> current = consumer;
        while (consume(current)) {
            reconnect = false;
            try {
                current = open();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, name + " stopped: it couldn't connect with the new Kafka settings: " + e.getMessage(), e);
                return;
            }
            consumer = current;
        }
    }

    /** Polls and handles records until stopped; true when it should reconnect. */
    private boolean consume(KafkaConsumer<String, byte[]> consumer) {
        try (consumer) {
            consumer.subscribe(List.of(definition.type().topic()), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                    partitions.forEach(p -> {
                        tries.remove(p);
                        resumeAt.remove(p);
                    });
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                }
            });
            while (running && !reconnect) {
                resumeDue(consumer);
                ConsumerRecords<String, byte[]> records = consumer.poll(POLL);
                Map<TopicPartition, OffsetAndMetadata> done = new LinkedHashMap<>();
                Set<TopicPartition> held = new HashSet<>();
                for (ConsumerRecord<String, byte[]> record : records) {
                    TopicPartition partition = new TopicPartition(record.topic(), record.partition());
                    if (held.contains(partition) || !running) {
                        continue;
                    }
                    if (handle(record, partition)) {
                        done.put(partition, new OffsetAndMetadata(record.offset() + 1));
                    } else {
                        held.add(partition);
                    }
                }
                if (!done.isEmpty()) {
                    consumer.commitSync(done);
                }
            }
        } catch (WakeupException e) {
            if (running && !reconnect) {
                LOG.log(System.Logger.Level.ERROR, name + " stopped: woken up while running.", e);
                return false;
            }
        } catch (RuntimeException e) {
            if (running && !kafka.stopping()) {
                LOG.log(System.Logger.Level.ERROR, name + " stopped: " + e.getMessage(), e);
            }
            return false;
        } finally {
            tries.clear();
            resumeAt.clear();
        }
        return running && reconnect && !kafka.stopping();
    }

    private void resumeDue(KafkaConsumer<String, byte[]> consumer) {
        if (resumeAt.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        var due = resumeAt.entrySet().stream().filter(e -> e.getValue() <= now).map(Map.Entry::getKey).toList();
        if (!due.isEmpty()) {
            due.forEach(resumeAt::remove);
            consumer.resume(due);
        }
    }

    /** Handles one record; false when it will be tried again, so its partition holds. */
    private boolean handle(ConsumerRecord<String, byte[]> record, TopicPartition partition) {
        String topic = record.topic();
        Map<String, String> headers = headers(record);
        int attempt = attempt(partition, record.offset());
        T event;
        try {
            event = definition.type().read(record.value(), headers.get(Kafka.TYPE_HEADER));
            definition.type().validate(event);
        } catch (RuntimeException e) {
            return deadLetter(record, partition, "The event couldn't be read as " + definition.type().type().getSimpleName() + ": "
                + e.getMessage(), attempt);
        }
        EventContext context = new EventContext(topic, record.partition(), record.offset(), record.key(), headers,
            Instant.ofEpochMilli(record.timestamp()), attempt);
        try {
            String tenant = headers.get(Kafka.TENANT_HEADER);
            DataScope scope = kafka.scope();
            TraceContext trace = kafka.tracing()
                ? TraceContext.continuedOrStarted(headers.get(TraceContext.TRACEPARENT), headers.get(TraceContext.TRACESTATE))
                : null;
            TraceContext.runIn(trace, () -> {
                if (scope != null && tenant != null) {
                    scope.runIn("tenant:" + tenant, () -> {
                        definition.handle(event, context);
                        return null;
                    });
                } else {
                    definition.handle(event, context);
                }
                return null;
            });
            tries.remove(partition);
            kafka.countHandled(topic, "handled");
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (!kafka.retryable(e)) {
                LOG.log(System.Logger.Level.ERROR, definition.source() + " failed on " + context.id() + " with "
                    + e.getClass().getSimpleName() + ", which isn't retryable; sending it to " + topic + Kafka.DEAD_LETTER_SUFFIX
                    + " without retries: " + e, e);
                return deadLetter(record, partition, e.toString(), attempt);
            }
            if (attempt >= definition.attempts()) {
                LOG.log(System.Logger.Level.ERROR, definition.source() + " failed on " + context.id() + " " + attempt
                    + " time(s); sending it to " + topic + Kafka.DEAD_LETTER_SUFFIX + ": " + e, e);
                return deadLetter(record, partition, e.toString(), attempt);
            }
            Duration wait = kafka.backoff(attempt + 1);
            LOG.log(System.Logger.Level.WARNING, definition.source() + " failed on " + context.id() + " (attempt " + attempt + " of "
                + definition.attempts() + "); trying again in " + wait.toMillis() + " ms: " + e);
            hold(partition, record.offset(), wait);
            kafka.countHandled(topic, "retried");
            return false;
        }
    }

    /** The attempt this is for the record: 1 the first time, then one more for each retry. */
    private int attempt(TopicPartition partition, long offset) {
        long[] t = tries.get(partition);
        if (t == null || t[0] != offset) {
            t = new long[] {offset, 0};
            tries.put(partition, t);
        }
        return (int) ++t[1];
    }

    /** Goes back to {@code offset} and pauses the partition for {@code wait}. */
    private void hold(TopicPartition partition, long offset, Duration wait) {
        consumer.seek(partition, offset);
        consumer.pause(List.of(partition));
        resumeAt.put(partition, System.currentTimeMillis() + wait.toMillis());
    }

    /** Sends the record to the dead-letter topic; false (try again later) when that fails too. */
    private boolean deadLetter(ConsumerRecord<String, byte[]> record, TopicPartition partition, String error, int attempt) {
        String target = record.topic() + Kafka.DEAD_LETTER_SUFFIX;
        ProducerRecord<String, byte[]> letter = new ProducerRecord<>(target, record.key(), record.value());
        for (Header h : record.headers()) {
            letter.headers().add(h);
        }
        letter.headers().add(header(Kafka.ERROR_HEADER, error.length() > 2000 ? error.substring(0, 2000) + "…" : error));
        letter.headers().add(header(Kafka.ORIGINAL_TOPIC_HEADER, record.topic()));
        letter.headers().add(header(Kafka.ORIGINAL_PARTITION_HEADER, String.valueOf(record.partition())));
        letter.headers().add(header(Kafka.ORIGINAL_OFFSET_HEADER, String.valueOf(record.offset())));
        letter.headers().add(header(Kafka.ATTEMPTS_HEADER, String.valueOf(attempt)));
        letter.headers().add(header("marlin-consumer", definition.source() + " (group " + group + ")"));
        try {
            kafka.send(letter);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "Couldn't send " + record.topic() + "/" + record.partition() + "/" + record.offset()
                + " to " + target + "; trying again later: " + e.getMessage());
            hold(partition, record.offset(), kafka.backoff(attempt + 1));
            return false;
        }
        tries.remove(partition);
        kafka.countHandled(record.topic(), "dead-lettered");
        return true;
    }

    private static RecordHeader header(String key, String value) {
        return new RecordHeader(key, value.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> headers(ConsumerRecord<String, byte[]> record) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Header h : record.headers()) {
            out.put(h.key(), h.value() == null ? "" : new String(h.value(), StandardCharsets.UTF_8));
        }
        return out;
    }
}
