package dev.blackmarlin.kafka;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * What the Dev UI shows about Kafka itself: how far each consumer group is behind, and the
 * latest dead letters. Each call uses short-lived clients and gives up after a few seconds.
 */
final class KafkaInspector {

    private static final long TIMEOUT_MS = 3_000;

    private final Map<String, Object> clientProperties;

    KafkaInspector(Map<String, Object> clientProperties) {
        this.clientProperties = clientProperties;
    }

    /** A dead letter: the original event's key, payload and why it failed. */
    record DeadLetter(int partition, long offset, String key, Instant at, String error, String consumer, String attempts,
                      String originalTopic, String originalOffset, String payload) {
    }

    /**
     * How many events each group hasn't handled yet, per topic: the end offsets minus the group's
     * committed offsets, summed over partitions. A group that hasn't committed on a partition
     * counts from its beginning.
     *
     * @param topicsByGroup the topics each group reads
     * @return "group|topic" to the lag
     */
    Map<String, Long> lag(Map<String, Set<String>> topicsByGroup) throws Exception {
        Map<String, Long> out = new LinkedHashMap<>();
        if (topicsByGroup.isEmpty()) {
            return out;
        }
        try (Admin admin = Admin.create(adminProperties())) {
            Set<String> topics = new java.util.TreeSet<>();
            topicsByGroup.values().forEach(topics::addAll);
            Set<String> existing = admin.listTopics().names().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            topics.retainAll(existing);
            if (topics.isEmpty()) {
                return out;
            }
            Map<String, TopicDescription> described = admin.describeTopics(topics).allTopicNames().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
            Map<TopicPartition, OffsetSpec> earliest = new HashMap<>();
            described.forEach((topic, d) -> d.partitions().forEach(p -> {
                latest.put(new TopicPartition(topic, p.partition()), OffsetSpec.latest());
                earliest.put(new TopicPartition(topic, p.partition()), OffsetSpec.earliest());
            }));
            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> ends = admin.listOffsets(latest).all()
                .get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> starts = admin.listOffsets(earliest).all()
                .get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            for (Map.Entry<String, Set<String>> e : topicsByGroup.entrySet()) {
                Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets(e.getKey())
                    .partitionsToOffsetAndMetadata().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                for (String topic : e.getValue()) {
                    if (!described.containsKey(topic)) {
                        continue;
                    }
                    long lag = 0;
                    for (var p : described.get(topic).partitions()) {
                        TopicPartition tp = new TopicPartition(topic, p.partition());
                        OffsetAndMetadata at = committed.get(tp);
                        long from = at != null ? at.offset() : starts.get(tp).offset();
                        lag += Math.max(0, ends.get(tp).offset() - from);
                    }
                    out.put(e.getKey() + "|" + topic, lag);
                }
            }
        }
        return out;
    }

    /**
     * The latest dead letters of {@code topic}, newest first, read from its {@code .dlt} topic
     * without joining a group.
     */
    List<DeadLetter> deadLetters(String topic, int limit) {
        String dlt = topic + Kafka.DEAD_LETTER_SUFFIX;
        Map<String, Object> props = new HashMap<>(clientProperties);
        props.put("enable.auto.commit", false);
        props.putIfAbsent("request.timeout.ms", (int) TIMEOUT_MS);
        props.putIfAbsent("default.api.timeout.ms", (int) TIMEOUT_MS);
        props.remove("group.id");
        List<DeadLetter> out = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(props, new StringDeserializer(), new ByteArrayDeserializer())) {
            Map<String, List<PartitionInfo>> topics = consumer.listTopics(Duration.ofMillis(TIMEOUT_MS));
            List<PartitionInfo> partitions = topics.get(dlt);
            if (partitions == null || partitions.isEmpty()) {
                return out;
            }
            List<TopicPartition> assigned = partitions.stream().map(p -> new TopicPartition(dlt, p.partition())).toList();
            consumer.assign(assigned);
            Map<TopicPartition, Long> ends = consumer.endOffsets(assigned, Duration.ofMillis(TIMEOUT_MS));
            Map<TopicPartition, Long> starts = consumer.beginningOffsets(assigned, Duration.ofMillis(TIMEOUT_MS));
            Map<TopicPartition, Long> remaining = new HashMap<>();
            for (TopicPartition tp : assigned) {
                long from = Math.max(starts.get(tp), ends.get(tp) - limit);
                consumer.seek(tp, from);
                if (ends.get(tp) > from) {
                    remaining.put(tp, ends.get(tp));
                }
            }
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
            while (!remaining.isEmpty() && System.nanoTime() < until) {
                for (ConsumerRecord<String, byte[]> r : consumer.poll(Duration.ofMillis(200))) {
                    out.add(new DeadLetter(r.partition(), r.offset(), r.key(), Instant.ofEpochMilli(r.timestamp()),
                        header(r, Kafka.ERROR_HEADER), header(r, "marlin-consumer"), header(r, Kafka.ATTEMPTS_HEADER),
                        header(r, Kafka.ORIGINAL_TOPIC_HEADER), header(r, Kafka.ORIGINAL_OFFSET_HEADER), preview(r.value())));
                    TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                    if (r.offset() + 1 >= remaining.getOrDefault(tp, Long.MAX_VALUE)) {
                        remaining.remove(tp);
                    }
                }
            }
        }
        out.sort(Comparator.comparing(DeadLetter::at).reversed());
        return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
    }

    private Map<String, Object> adminProperties() {
        Map<String, Object> props = new HashMap<>(clientProperties);
        props.putIfAbsent("request.timeout.ms", (int) TIMEOUT_MS);
        props.putIfAbsent("default.api.timeout.ms", (int) TIMEOUT_MS);
        return props;
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    /** The payload as text, cut at 2,000 characters. */
    static String preview(byte[] payload) {
        if (payload == null) {
            return null;
        }
        String text = new String(payload, StandardCharsets.UTF_8);
        return text.length() > 2000 ? text.substring(0, 2000) + "…" : text;
    }

    /** Turns the checked failures of the Admin client into one message. */
    static String reason(Exception e) {
        Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        if (cause instanceof TimeoutException || cause instanceof org.apache.kafka.common.errors.TimeoutException) {
            return "Kafka didn't answer within " + TIMEOUT_MS / 1000 + " s";
        }
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }
}
